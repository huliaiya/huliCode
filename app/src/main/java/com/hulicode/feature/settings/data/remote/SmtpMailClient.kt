package com.hulicode.feature.settings.data.remote

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class SmtpMailConfig(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val from: String,
    val to: String,
    val security: String
)

/** 轻量 SMTP 客户端：支持 SSL / STARTTLS / 明文、AUTH LOGIN，发送纯文本 UTF-8 邮件。 */
object SmtpMailClient {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    fun send(config: SmtpMailConfig, subject: String, body: String) {
        val host = config.host.trim()
        val port = config.port
        val from = config.from.trim()
        val recipients = config.to.split(Regex("[,;，；\\n]"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        require(host.isNotBlank()) { "SMTP 服务器不能为空" }
        require(port in 1..65535) { "SMTP 端口无效" }
        require(from.isNotBlank()) { "发件人不能为空" }
        require(recipients.isNotEmpty()) { "收件人不能为空" }

        val security = config.security.uppercase(Locale.US)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var socket: Socket? = null
        try {
            val initial = if (security == "SSL") {
                (sslFactory.createSocket() as SSLSocket).apply {
                    connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    soTimeout = READ_TIMEOUT_MS
                    startHandshake()
                }
            } else {
                Socket().apply {
                    connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    soTimeout = READ_TIMEOUT_MS
                }
            }
            socket = initial
            val session = Session(initial)
            session.expect(220)
            session.ehlo()
            if (security == "STARTTLS") {
                session.command("STARTTLS", 220)
                val sslSocket = sslFactory
                    .createSocket(initial, host, port, true) as SSLSocket
                sslSocket.soTimeout = READ_TIMEOUT_MS
                sslSocket.startHandshake()
                socket = sslSocket
                session.replaceSocket(sslSocket)
                session.ehlo()
            }
            if (config.username.isNotBlank()) {
                session.command("AUTH LOGIN", 334)
                session.command(Base64.getEncoder().encodeToString(config.username.toByteArray(Charsets.UTF_8)), 334)
                session.command(Base64.getEncoder().encodeToString(config.password.toByteArray(Charsets.UTF_8)), 235)
            }
            session.command("MAIL FROM:<$from>", 250)
            recipients.forEach { recipient -> session.command("RCPT TO:<$recipient>", 250, 251) }
            session.command("DATA", 354)
            session.writeData(buildMessage(from, recipients, subject, body))
            session.expect(250)
            runCatching { session.command("QUIT", 221) }
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun buildMessage(
        from: String,
        recipients: List<String>,
        subject: String,
        body: String
    ): String {
        val encodedSubject = Base64.getEncoder().encodeToString(subject.toByteArray(Charsets.UTF_8))
        val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(Date())
        val headers = buildString {
            append("From: <$from>\r\n")
            append("To: ${recipients.joinToString(", ") { "<$it>" }}\r\n")
            append("Subject: =?UTF-8?B?$encodedSubject?=\r\n")
            append("Date: $date\r\n")
            append("Message-ID: <${UUID.randomUUID()}@hulicode>\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("Content-Transfer-Encoding: 8bit\r\n")
        }
        val normalizedBody = body.replace("\r\n", "\n").replace('\r', '\n')
        val dotStuffed = normalizedBody.split('\n').joinToString("\r\n") { line ->
            if (line.startsWith(".")) ".$line" else line
        }
        return headers + "\r\n" + dotStuffed + "\r\n.\r\n"
    }

    private class Session(socket: Socket) {
        private var reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        private var writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

        fun replaceSocket(next: Socket) {
            reader = BufferedReader(InputStreamReader(next.getInputStream(), Charsets.UTF_8))
            writer = BufferedWriter(OutputStreamWriter(next.getOutputStream(), Charsets.UTF_8))
        }

        fun ehlo() {
            write("EHLO hulicode")
            expect(250)
        }

        fun command(command: String, vararg expected: Int) {
            write(command)
            expect(*expected)
        }

        fun writeData(data: String) {
            writer.write(data)
            writer.flush()
        }

        fun expect(vararg expected: Int) {
            val response = readResponse()
            val code = response.take(3).toIntOrNull()
                ?: throw IOException("SMTP 响应格式错误：$response")
            if (code !in expected) throw IOException("SMTP 错误：$response")
        }

        private fun write(line: String) {
            writer.write(line)
            writer.write("\r\n")
            writer.flush()
        }

        private fun readResponse(): String {
            val first = reader.readLine() ?: throw IOException("SMTP 连接已关闭")
            val result = StringBuilder(first)
            var line = first
            while (line.length >= 4 && line[3] == '-') {
                line = reader.readLine() ?: throw IOException("SMTP 连接已关闭")
                result.append('\n').append(line)
            }
            return result.toString()
        }
    }
}
