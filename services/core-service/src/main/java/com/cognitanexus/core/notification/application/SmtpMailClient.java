package com.cognitanexus.core.notification.application;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 基于 JDK 标准库的 QQ SMTP-over-TLS（465 端口，AUTH LOGIN）发信客户端。
 *
 * <p>不引入外部邮件依赖；支持压测关闭模式（{@code SMTP_ENABLED=false}）；严格阻断主题与地址中的
 * CR/LF 注入，日志不输出账号口令或邮件验证码正文。
 */
@Component
public class SmtpMailClient {

  private final boolean enabled;
  private final String host;
  private final int port;
  private final String username;
  private final String password;
  private final int timeoutMs;
  private final boolean useTls;

  @Autowired
  public SmtpMailClient(
      @Value("${cn.mail.smtp.enabled:false}") boolean enabled,
      @Value("${cn.mail.smtp.host:smtp.qq.com}") String host,
      @Value("${cn.mail.smtp.port:465}") int port,
      @Value("${cn.mail.smtp.username:}") String username,
      @Value("${cn.mail.smtp.password:}") String password,
      @Value("${cn.mail.smtp.timeout-ms:10000}") int timeoutMs) {
    this(enabled, host, port, username, password, timeoutMs, true);
  }

  SmtpMailClient(
      boolean enabled,
      String host,
      int port,
      String username,
      String password,
      int timeoutMs,
      boolean useTls) {
    this.enabled = enabled;
    this.host = host == null ? "" : host.strip();
    this.port = port;
    this.username = username == null ? "" : username.strip();
    this.password = password == null ? "" : password.strip();
    this.timeoutMs = Math.max(timeoutMs, 1000);
    this.useTls = useTls;
  }

  public boolean enabled() {
    return enabled && !host.isEmpty() && !username.isEmpty() && !password.isEmpty();
  }

  public void send(String recipient, String subject, String bodyText) throws IOException {
    if (!enabled()) {
      throw new IllegalStateException("SMTP delivery is disabled or incomplete");
    }
    String cleanTo = sanitizeHeader(recipient, "收件人邮箱");
    String cleanSubject = sanitizeHeader(subject, "邮件主题");
    String cleanFrom = sanitizeHeader(username, "发件人邮箱");
    String safeBody = bodyText == null ? "" : bodyText.replace("\r\n", "\n").replace("\r", "\n");

    try (Socket socket = openSocket()) {
      socket.setSoTimeout(timeoutMs);
      var reader =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
      var writer =
          new BufferedWriter(
              new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

      expectCode(reader, 220);
      command(writer, reader, "EHLO cognitanexus.local", 250);
      command(writer, reader, "AUTH LOGIN", 334);
      command(writer, reader, b64(cleanFrom), 334);
      command(writer, reader, b64(password), 235);
      command(writer, reader, "MAIL FROM:<" + cleanFrom + ">", 250);
      command(writer, reader, "RCPT TO:<" + cleanTo + ">", 250);
      command(writer, reader, "DATA", 354);

      String encodedSubject = "=?UTF-8?B?" + b64(cleanSubject) + "?=";
      String messageId = "<" + UUID.randomUUID() + "@cognitanexus.local>";
      String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now());
      writer.write("From: CognitaNexus <" + cleanFrom + ">\r\n");
      writer.write("To: <" + cleanTo + ">\r\n");
      writer.write("Subject: " + encodedSubject + "\r\n");
      writer.write("Date: " + date + "\r\n");
      writer.write("Message-ID: " + messageId + "\r\n");
      writer.write("MIME-Version: 1.0\r\n");
      writer.write("Content-Type: text/plain; charset=UTF-8\r\n");
      writer.write("Content-Transfer-Encoding: base64\r\n");
      writer.write("\r\n");
      String bodyBase64 =
          Base64.getMimeEncoder(76, new byte[] {'\r', '\n'})
              .encodeToString(safeBody.getBytes(StandardCharsets.UTF_8));
      writer.write(bodyBase64);
      writer.write("\r\n.\r\n");
      writer.flush();
      expectCode(reader, 250);

      writer.write("QUIT\r\n");
      writer.flush();
    }
  }

  private Socket openSocket() throws IOException {
    if (!useTls) {
      if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) {
        throw new IllegalStateException("Plain SMTP is only permitted for loopback tests");
      }
      Socket plain = new Socket();
      plain.connect(new InetSocketAddress(host, port), timeoutMs);
      return plain;
    }
    SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
    socket.connect(new InetSocketAddress(host, port), timeoutMs);
    SSLParameters params = socket.getSSLParameters();
    params.setEndpointIdentificationAlgorithm("HTTPS");
    socket.setSSLParameters(params);
    socket.startHandshake();
    return socket;
  }

  private static void command(
      BufferedWriter writer, BufferedReader reader, String line, int expected) throws IOException {
    writer.write(line);
    writer.write("\r\n");
    writer.flush();
    expectCode(reader, expected);
  }

  private static void expectCode(BufferedReader reader, int expected) throws IOException {
    String line;
    int code = -1;
    while ((line = reader.readLine()) != null) {
      if (line.length() < 3) {
        throw new IOException("Malformed SMTP response");
      }
      code = Integer.parseInt(line.substring(0, 3));
      if (line.length() == 3 || line.charAt(3) == ' ') {
        break;
      }
    }
    if (code != expected) {
      throw new IOException("SMTP unexpected reply code " + code + " (expected " + expected + ")");
    }
  }

  static String sanitizeHeader(String value, String label) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(label + "不能为空");
    }
    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
      throw new IllegalArgumentException(label + "包含非法换行字符");
    }
    return value.strip();
  }

  private static String b64(String text) {
    return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }
}
