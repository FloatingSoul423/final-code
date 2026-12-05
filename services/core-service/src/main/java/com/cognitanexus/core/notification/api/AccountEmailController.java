package com.cognitanexus.core.notification.api;

import com.cognitanexus.core.notification.application.AccountEmailService;
import com.cognitanexus.core.platform.security.ActorContextHolder;
import com.cognitanexus.core.platform.web.ApiResponse;
import com.cognitanexus.core.platform.web.TraceIdHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 账号通知邮箱绑定与验证端点（仅操作本人账号）。 */
@RestController
@RequestMapping("/api/v1/account/email")
public class AccountEmailController {

  private final AccountEmailService service;

  public AccountEmailController(AccountEmailService service) {
    this.service = service;
  }

  @GetMapping
  public ResponseEntity<ApiResponse<AccountEmailService.EmailStatus>> status() {
    return ResponseEntity.ok(
        ApiResponse.ok(
            service.status(ActorContextHolder.currentOrNull()), TraceIdHolder.current()));
  }

  @PostMapping("/verification-code")
  public ResponseEntity<ApiResponse<AccountEmailService.VerificationDispatch>> requestCode(
      @RequestBody EmailRequest body) {
    return ResponseEntity.ok(
        ApiResponse.ok(
            service.requestVerificationCode(
                ActorContextHolder.currentOrNull(), body == null ? null : body.email()),
            TraceIdHolder.current()));
  }

  @PostMapping("/verify")
  public ResponseEntity<ApiResponse<AccountEmailService.EmailStatus>> verify(
      @RequestBody VerifyEmailRequest body) {
    return ResponseEntity.ok(
        ApiResponse.ok(
            service.verifyEmail(
                ActorContextHolder.currentOrNull(),
                body == null ? null : body.email(),
                body == null ? null : body.code()),
            TraceIdHolder.current()));
  }

  @DeleteMapping
  public ResponseEntity<ApiResponse<AccountEmailService.EmailStatus>> unbind() {
    return ResponseEntity.ok(
        ApiResponse.ok(
            service.unbindEmail(ActorContextHolder.currentOrNull()), TraceIdHolder.current()));
  }

  public record EmailRequest(String email) {}

  public record VerifyEmailRequest(String email, String code) {}
}
