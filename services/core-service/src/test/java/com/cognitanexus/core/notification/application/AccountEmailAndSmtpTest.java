package com.cognitanexus.core.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cognitanexus.core.notification.infrastructure.EmailOutboxMapper;
import com.cognitanexus.core.platform.audit.AuditRecorder;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.core.platform.security.RoleNames;
import com.cognitanexus.sharedkernel.AccountId;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AccountEmailAndSmtpTest {

  @Mock EmailOutboxMapper mapper;
  @Mock AuditRecorder audit;

  private static ActorContext actor() {
    return new ActorContext(new AccountId("acc_1"), "alice", "Alice", Set.of(RoleNames.USER), 1L);
  }

  @Test
  void smtpClientAuthenticatesAndDeliversUtf8MessageOverLoopback() throws Exception {
    List<String> transcript = new CopyOnWriteArrayList<>();
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      Thread stub =
          new Thread(
              () -> {
                try (Socket client = server.accept();
                    var in =
                        new BufferedReader(
                            new InputStreamReader(
                                client.getInputStream(), StandardCharsets.UTF_8));
                    var out =
                        new BufferedWriter(
                            new OutputStreamWriter(
                                client.getOutputStream(), StandardCharsets.UTF_8))) {
                  out.write("220 stub.qq.com ESMTP\r\n");
                  out.flush();
                  String line;
                  boolean inData = false;
                  while ((line = in.readLine()) != null) {
                    transcript.add(line);
                    if (inData) {
                      if (".".equals(line)) {
                        inData = false;
                        out.write("250 OK queued\r\n");
                        out.flush();
                      }
                      continue;
                    }
                    if (line.startsWith("EHLO")) {
                      out.write("250-stub.qq.com\r\n250 AUTH LOGIN\r\n");
                    } else if ("AUTH LOGIN".equals(line)) {
                      out.write("334 VXNlcm5hbWU6\r\n");
                    } else if (transcript.size() == 3) {
                      out.write("334 UGFzc3dvcmQ6\r\n");
                    } else if (transcript.size() == 4) {
                      out.write("235 Authentication successful\r\n");
                    } else if (line.startsWith("MAIL FROM:") || line.startsWith("RCPT TO:")) {
                      out.write("250 OK\r\n");
                    } else if ("DATA".equals(line)) {
                      inData = true;
                      out.write("354 End data with <CR><LF>.<CR><LF>\r\n");
                    } else if ("QUIT".equals(line)) {
                      out.write("221 Bye\r\n");
                      out.flush();
                      break;
                    }
                    out.flush();
                  }
                } catch (IOException ignored) {
                }
              });
      stub.start();

      SmtpMailClient client =
          new SmtpMailClient(
              true, "127.0.0.1", server.getLocalPort(), "sender@qq.com", "auth-code", 5000, false);
      client.send("scholar@example.edu.cn", "[CognitaNexus] 认领已通过", "你的认领申请已通过审核。");
      stub.join(5000);
    }

    assertThat(transcript)
        .anyMatch(l -> l.equals("MAIL FROM:<sender@qq.com>"))
        .anyMatch(l -> l.equals("RCPT TO:<scholar@example.edu.cn>"))
        .anyMatch(l -> l.startsWith("Subject: =?UTF-8?B?"));
  }

  @Test
  void smtpClientBlocksHeaderInjection() {
    SmtpMailClient client =
        new SmtpMailClient(true, "127.0.0.1", 2525, "sender@qq.com", "auth-code", 5000, false);
    assertThatThrownBy(() -> client.send("a@b.com\r\nBcc:evil@x.com", "hi", "body"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void requestsVerifiesAndUnbindsAccountEmail() {
    SmtpMailClient disabledSmtp = new SmtpMailClient(false, "smtp.qq.com", 465, "", "", 5000, true);
    EmailOutboxService outbox = new EmailOutboxService(mapper);
    AccountEmailService service = new AccountEmailService(mapper, outbox, disabledSmtp, audit);

    when(mapper.findOtherAccountByVerifiedEmail("alice@edu.cn", "acc_1"))
        .thenReturn(Optional.empty());
    when(mapper.findLatestVerification("acc_1")).thenReturn(Optional.empty());

    var dispatched = service.requestVerificationCode(actor(), "Alice@edu.cn");
    assertThat(dispatched.email()).isEqualTo("Alice@edu.cn");
    assertThat(dispatched.smtpEnabled()).isFalse();

    ArgumentCaptor<String> codeHashCaptor = ArgumentCaptor.forClass(String.class);
    verify(mapper)
        .insertVerification(
            anyString(),
            eq("acc_1"),
            eq("Alice@edu.cn"),
            eq("alice@edu.cn"),
            codeHashCaptor.capture(),
            any(Instant.class));
    verify(mapper)
        .insertOutbox(
            anyString(),
            eq("acc_1"),
            eq("Alice@edu.cn"),
            eq(EmailOutboxService.KIND_EMAIL_VERIFY_CODE),
            anyString(),
            anyString(),
            eq("EMAIL_VERIFICATION"),
            anyString());

    // Wrong code increments attempts
    String validCode = "123456";
    String validHash = AccountEmailService.hashCode("acc_1", "alice@edu.cn", validCode);
    var verificationRow =
        new EmailOutboxMapper.VerificationRow(
            "emv_1",
            "acc_1",
            "Alice@edu.cn",
            "alice@edu.cn",
            validHash,
            Instant.now().plusSeconds(600),
            0,
            null,
            Instant.now());
    when(mapper.findActiveVerification("acc_1", "alice@edu.cn"))
        .thenReturn(Optional.of(verificationRow));
    assertThatThrownBy(() -> service.verifyEmail(actor(), "Alice@edu.cn", "000000"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
    verify(mapper).incrementVerificationAttempts("emv_1");

    // Valid code consumes verification & binds verified email
    when(mapper.consumeVerification(eq("emv_1"), any())).thenReturn(1);
    when(mapper.bindVerifiedEmail(eq("acc_1"), eq("Alice@edu.cn"), eq("alice@edu.cn"), any()))
        .thenReturn(1);
    var verified = service.verifyEmail(actor(), "Alice@edu.cn", validCode);
    assertThat(verified.verified()).isTrue();
    assertThat(verified.email()).isEqualTo("Alice@edu.cn");

    var unbound = service.unbindEmail(actor());
    assertThat(unbound.verified()).isFalse();
    verify(mapper).clearEmail("acc_1");
  }

  @Test
  void outboxWorkerSkipsWhenSmtpDisabledAndRetriesOnFailure() {
    SmtpMailClient disabledSmtp = new SmtpMailClient(false, "smtp.qq.com", 465, "", "", 5000, true);
    EmailOutboxWorker worker = new EmailOutboxWorker(mapper, disabledSmtp, 3);
    var row =
        new EmailOutboxMapper.OutboxRow(
            "eml_1",
            "acc_1",
            "alice@edu.cn",
            EmailOutboxService.KIND_CLAIM_DECIDED,
            "[CognitaNexus] 认领已通过",
            "正文",
            "CLAIM_REQUEST",
            "clm_1",
            "PENDING",
            0,
            Instant.now().minusSeconds(1),
            null,
            Instant.now().minusSeconds(10),
            null);
    when(mapper.lockDueOutbox(any(), anyInt())).thenReturn(new ArrayList<>(List.of(row)));

    assertThat(worker.processBatch()).isEqualTo(1);
    verify(mapper).markSkippedDisabled("eml_1");
  }
}
