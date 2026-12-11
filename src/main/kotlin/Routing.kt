package com.example

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.serialization.Serializable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID

@Serializable
data class AuthRequest(val email: String)

@Serializable
data class AdminLoginRequest(val login: String, val password: String)

@Serializable
data class AuthResponse(val userId: Int, val email: String, val role: String)

@Serializable
data class FileItemDto(
    val id: Int,
    val filename: String,
    val downloadToken: String,
    val fileExpiresAt: String,
    val linkExpiresAt: String,
    val isPublic: Boolean,
    val createdAt: String,
    val ownerEmail: String
)

fun getDbConnection(asAdmin: Boolean = false): Connection {
    val host = "hayabusa.proxy.rlwy.net"
    val port = "29928"
    val url = "jdbc:mariadb://$host:$port/lezhbishe_db?allowPublicKeyRetrieval=true&useSSL=false"

    return if (asAdmin) {
        DriverManager.getConnection(url, "app_admin", "admin_pass")
    } else {
        DriverManager.getConnection(url, "app_user", "user_pass")
    }
}

fun Application.configureRouting() {
    val uploadDir = File("uploads").apply { if (!exists()) mkdirs() }

    routing {
        get("/") {
            call.respondText("Сервер ЛЕЖБИЩЕ успешно работает!")
        }

        post("/auth") {
            val req = call.receive<AuthRequest>()
            getDbConnection().use { conn ->
                val insertStmt = conn.prepareStatement("INSERT IGNORE INTO users (email) VALUES (?)")
                insertStmt.setString(1, req.email)
                insertStmt.executeUpdate()

                val selectStmt = conn.prepareStatement("SELECT id, email, role FROM users WHERE email = ?")
                selectStmt.setString(1, req.email)
                val rs = selectStmt.executeQuery()
                if (rs.next()) {
                    call.respond(AuthResponse(rs.getInt("id"), rs.getString("email"), rs.getString("role")))
                } else {
                    call.respond(HttpStatusCode.InternalServerError, "Ошибка авторизации")
                }
            }
        }

        post("/admin/login") {
            val req = call.receive<AdminLoginRequest>()
            if (req.login == "admin" && req.password == "admin1234") {
                val adminEmail = "admin@lezhbishe.local"
                 getDbConnection(asAdmin = true).use { conn ->
                    val stmt = conn.prepareStatement(
                        "INSERT INTO users (email, role) VALUES (?, 'admin') ON DUPLICATE KEY UPDATE role = 'admin'"
                    )
                    stmt.setString(1, adminEmail)
                    stmt.executeUpdate()

                    val sel = conn.prepareStatement("SELECT id, email, role FROM users WHERE email = ?")
                    sel.setString(1, adminEmail)
                    val rs = sel.executeQuery()
                    if (rs.next()) {
                        call.respond(AuthResponse(rs.getInt("id"), rs.getString("email"), rs.getString("role")))
                        return@post
                    }
                }
            }
            call.respond(HttpStatusCode.Unauthorized, "Неверный логин или пароль администратора")
        }
        post("/upload") {
            val multipart = call.receiveMultipart()
            var ownerEmail = ""
            var fileHours = 0L
            var fileMinutes = 0L
            var linkHours = 0L
            var linkMinutes = 0L
            var isPublic = true
            var allowedEmails = ""
            var savedFileName = ""
            var savedFilePath = ""

            multipart.forEachPart { part ->
                when (part) {
                    is PartData.FormItem -> {
                        when (part.name) {
                            "email" -> ownerEmail = part.value
                            "fileHours" -> fileHours = part.value.toLongOrNull() ?: 0L
                            "fileMinutes" -> fileMinutes = part.value.toLongOrNull() ?: 0L
                            "linkHours" -> linkHours = part.value.toLongOrNull() ?: 0L
                            "linkMinutes" -> linkMinutes = part.value.toLongOrNull() ?: 0L
                            "isPublic" -> isPublic = part.value.toBooleanStrictOrNull() ?: true
                            "allowedEmails" -> allowedEmails = part.value
                        }
                    }
                    is PartData.FileItem -> {
                        savedFileName = part.originalFileName ?: "file_${System.currentTimeMillis()}"
                        val uniqueDiskName = "${UUID.randomUUID()}_$savedFileName"
                        val fileOnDisk = File(uploadDir, uniqueDiskName)
                        savedFilePath = fileOnDisk.absolutePath

                        val channel = part.provider()
                        fileOnDisk.outputStream().use { out ->
                            val buffer = ByteArray(8192)
                            while (!channel.isClosedForRead) {
                                val read = channel.readAvailable(buffer)
                                if (read > 0) out.write(buffer, 0, read)
                            }
                        }
                    }
                    else -> {}
                }
                part.dispose()
            }

            if (savedFilePath.isEmpty() || ownerEmail.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, "Не передан файл или email владельца")
                return@post
            }

            val totalFileMins = if (fileHours == 0L && fileMinutes == 0L) 60L else fileHours * 60 + fileMinutes
            val totalLinkMins = if (linkHours == 0L && linkMinutes == 0L) totalFileMins else linkHours * 60 + linkMinutes

            val token = UUID.randomUUID().toString().replace("-", "")
            val now = LocalDateTime.now()
            val fileExpires = Timestamp.valueOf(now.plusMinutes(totalFileMins))
            val linkExpires = Timestamp.valueOf(now.plusMinutes(totalLinkMins))

            getDbConnection().use { conn ->
                val userStmt = conn.prepareStatement("SELECT id FROM users WHERE email = ?")
                userStmt.setString(1, ownerEmail)
                val userRs = userStmt.executeQuery()
                if (!userRs.next()) {
                    call.respond(HttpStatusCode.NotFound, "Пользователь не найден")
                    return@post
                }
                val ownerId = userRs.getInt("id")

                val insertFile = conn.prepareStatement(
                    """INSERT INTO files (owner_id, filename, storage_path, download_token, file_expires_at, link_expires_at, is_public) 
                       VALUES (?, ?, ?, ?, ?, ?, ?)""",
                    java.sql.Statement.RETURN_GENERATED_KEYS
                )
                insertFile.setInt(1, ownerId)
                insertFile.setString(2, savedFileName)
                insertFile.setString(3, savedFilePath)
                insertFile.setString(4, token)
                insertFile.setTimestamp(5, fileExpires)
                insertFile.setTimestamp(6, linkExpires)
                insertFile.setBoolean(7, isPublic)
                insertFile.executeUpdate()

                val keys = insertFile.generatedKeys
                if (keys.next() && !isPublic && allowedEmails.isNotBlank()) {
                    val fileId = keys.getInt(1)
                    val accessStmt = conn.prepareStatement("INSERT IGNORE INTO file_access (file_id, allowed_email) VALUES (?, ?)")
                    allowedEmails.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { allowed ->
                        accessStmt.setInt(1, fileId)
                        accessStmt.setString(2, allowed)
                        accessStmt.executeUpdate()
                    }
                }
            }

            call.respond(mapOf("status" to "ok", "token" to token))
        }

        get("/files") {
            val email = call.request.queryParameters["email"] ?: ""
            val list = mutableListOf<FileItemDto>()

            getDbConnection().use { conn ->
                conn.prepareCall("{CALL cleanup_expired_files()}").execute()

                var isAdmin = false
                val roleStmt = conn.prepareStatement("SELECT role FROM users WHERE email = ?")
                roleStmt.setString(1, email)
                val roleRs = roleStmt.executeQuery()
                if (roleRs.next() && roleRs.getString("role").equals("admin", ignoreCase = true)) {
                    isAdmin = true
                }

                val sql = if (isAdmin) {
                    """SELECT f.id, f.filename, f.download_token, f.file_expires_at, f.link_expires_at,
                              f.is_public, f.created_at, u.email AS owner_email
                       FROM files f JOIN users u ON f.owner_id = u.id ORDER BY f.file_expires_at ASC"""
                } else {
                    """SELECT DISTINCT f.id, f.filename, f.download_token, f.file_expires_at, f.link_expires_at,
                              f.is_public, f.created_at, u.email AS owner_email
                       FROM files f JOIN users u ON f.owner_id = u.id
                       LEFT JOIN file_access fa ON f.id = fa.file_id
                       WHERE u.email = ? OR f.is_public = TRUE OR fa.allowed_email = ?
                       ORDER BY f.file_expires_at ASC"""
                }

                val stmt = conn.prepareStatement(sql)
                if (!isAdmin) {
                    stmt.setString(1, email)
                    stmt.setString(2, email)
                }

                val rs = stmt.executeQuery()
                while (rs.next()) {
                    list.add(
                        FileItemDto(
                            id = rs.getInt("id"),
                            filename = rs.getString("filename"),
                            downloadToken = rs.getString("download_token"),
                            fileExpiresAt = rs.getString("file_expires_at").substring(0, 16),
                            linkExpiresAt = rs.getString("link_expires_at").substring(0, 16),
                            isPublic = rs.getBoolean("is_public"),
                            createdAt = rs.getString("created_at").substring(0, 16),
                            ownerEmail = rs.getString("owner_email")
                        )
                    )
                }
            }
            call.respond(list)
        }

        get("/download/{token}") {
            val token = call.parameters["token"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val requesterEmail = call.request.queryParameters["email"] ?: ""

            getDbConnection().use { conn ->
                val stmt = conn.prepareStatement(
                    """SELECT f.id, f.filename, f.storage_path, f.file_expires_at, f.link_expires_at, f.is_public, u.email AS owner_email
                       FROM files f JOIN users u ON f.owner_id = u.id WHERE f.download_token = ?"""
                )
                stmt.setString(1, token)
                val rs = stmt.executeQuery()
                if (!rs.next()) return@get call.respond(HttpStatusCode.NotFound, "Файл не найден или удален")

                val now = Timestamp.valueOf(LocalDateTime.now())
                if (rs.getTimestamp("file_expires_at").before(now) || rs.getTimestamp("link_expires_at").before(now)) {
                    return@get call.respond(HttpStatusCode.Gone, "Срок действия ссылки или файла истек")
                }

                val isPublic = rs.getBoolean("is_public")
                val ownerEmail = rs.getString("owner_email")
                val fileId = rs.getInt("id")

                var isAdmin = false
                val roleStmt = conn.prepareStatement("SELECT role FROM users WHERE email = ?")
                roleStmt.setString(1, requesterEmail)
                val roleRs = roleStmt.executeQuery()
                if (roleRs.next() && roleRs.getString("role").equals("admin", ignoreCase = true)) {
                    isAdmin = true
                }

                if (!isAdmin && !isPublic && !ownerEmail.equals(requesterEmail, ignoreCase = true)) {
                    val accessStmt = conn.prepareStatement("SELECT 1 FROM file_access WHERE file_id = ? AND allowed_email = ?")
                    accessStmt.setInt(1, fileId)
                    accessStmt.setString(2, requesterEmail)
                    if (!accessStmt.executeQuery().next()) {
                        return@get call.respond(HttpStatusCode.Forbidden, "Нет доступа к приватному файлу")
                    }
                }

                val file = File(rs.getString("storage_path"))
                if (!file.exists()) return@get call.respond(HttpStatusCode.NotFound, "Файл отсутствует на диске")

                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, rs.getString("filename")).toString()
                )
                call.respondFile(file)
            }
        }
      delete("/delete/{id}") {
    val id = call.parameters["id"]?.toIntOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest)
    val requesterEmail = call.request.queryParameters["email"] ?: ""
    val useAdminRole = requesterEmail == "admin@lezhbishe.local"
    getDbConnection(asAdmin = useAdminRole).use { conn ->

                var isAdmin = false
                val roleStmt = conn.prepareStatement("SELECT role FROM users WHERE email = ?")
                roleStmt.setString(1, requesterEmail)
                val roleRs = roleStmt.executeQuery()
                if (roleRs.next() && roleRs.getString("role").equals("admin", ignoreCase = true)) {
                    isAdmin = true
                }
                val selectStmt = conn.prepareStatement(
                    "SELECT f.storage_path, u.email AS owner_email FROM files f JOIN users u ON f.owner_id = u.id WHERE f.id = ?"
                )
                selectStmt.setInt(1, id)
                val rs = selectStmt.executeQuery()
                if (!rs.next()) return@delete call.respond(HttpStatusCode.NotFound, "Файл не найден")
                val ownerEmail = rs.getString("owner_email")
                if (!isAdmin && !ownerEmail.equals(requesterEmail, ignoreCase = true)) {
                    return@delete call.respond(HttpStatusCode.Forbidden, "Удалять может только владелец или администратор")
                }
                File(rs.getString("storage_path")).delete()
                val delStmt = conn.prepareStatement("DELETE FROM files WHERE id = ?")
                delStmt.setInt(1, id)
                delStmt.executeUpdate()
            }
            call.respond(mapOf("status" to "deleted"))
        }
    }
}
