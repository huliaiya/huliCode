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
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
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
        // 地址与主题进邮件头：拒绝 CR/LF，防 SMTP 头注入拼出额外收件人或伪造头。
        require(listOf(host, from).none { it.contains('\r') || it.contains('\n') }) { "SMTP 地址格式无效" }
        require(recipients.none { it.contains('\r') || it.contains('\n') || it.contains('<') || it.contains('>') }) {
            "收件人格式无效"
        }
        require(!from.contains('<') && !from.contains('>')) { "发件人格式无效" }

        val security = config.security.uppercase(Locale.US)
        require(security in setOf("SSL", "STARTTLS", "NONE", "")) { "SMTP 加密方式无效" }
        // 明文通道带密码等于把凭据裸发到网络：仅允许本机/局域网字面地址的本地中继，
        // 公网服务器必须走 SSL 或 STARTTLS。主机名不做 DNS 解析判定，避免解析结果被操纵绕过。
        if ((security == "NONE" || security.isEmpty()) && config.username.isNotBlank() &&
            !isLocalOrPrivateHost(host)
        ) {
            throw IOException("SMTP 明文连接不允许发送密码，请改用 SSL 或 STARTTLS")
        }
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var socket: Socket? = null
        try {
            val initial = if (security == "SSL") {
                (sslFactory.createSocket() as SSLSocket).apply {
                    connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    soTimeout = READ_TIMEOUT_MS
                    applyTlsParameters(host)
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
                sslSocket.applyTlsParameters(host)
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

    // SSLSocket 默认只校验证书链、不校验主机名：不设 endpointIdentificationAlgorithm 时，
    // 任意有效证书（哪怕是别的域名的）都能冒充 SMTP 服务器截获 AUTH 密码。
    // 设为 HTTPS 走与浏览器一致的主机名校验，并带 SNI 让共用 IP 的服务器选对证书。
    private fun SSLSocket.applyTlsParameters(host: String) {
        sslParameters = smtpSslParameters(host, sslParameters)
        enabledProtocols = enabledProtocols.filter { it in setOf("TLSv1.2", "TLSv1.3") }
            .ifEmpty { enabledProtocols.toList() }.toTypedArray()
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

// 主机名校验参数：endpointIdentificationAlgorithm 必须为 HTTPS，SNI 仅对域名设置
// （IP 字面量不是合法 SNI，证书的 IP SAN 由主机名校验本身比对）。
internal fun smtpSslParameters(host: String, base: SSLParameters = SSLParameters()): SSLParameters =
    base.apply {
        endpointIdentificationAlgorithm = "HTTPS"
        if (!isIpLiteral(host)) {
            serverNames = listOf(SNIHostName(host))
        }
    }

internal fun isIpLiteral(host: String): Boolean {
    val h = host.trim().removePrefix("[").removeSuffix("]")
    if (h.contains(':')) return h.all { it.isDigit() || it in "abcdefABCDEF:." }
    val parts = h.split('.')
    return parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }
}

// 本机/局域网字面地址判定（明文 SMTP 本地中继例外）：localhost、回环、私网、链路本地。
internal fun isLocalOrPrivateHost(host: String): Boolean {
    val h = host.trim().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
    if (h == "localhost") return true
    if (h.contains(':') && (h == "::1" || h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd"))) return true
    val parts = h.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4 || parts.any { it !in 0..255 }) return false
    return parts[0] == 127 || parts[0] == 10 ||
        (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168) ||
        (parts[0] == 169 && parts[1] == 254)
}
