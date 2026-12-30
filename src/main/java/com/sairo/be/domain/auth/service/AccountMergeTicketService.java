package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.SignedTicketService.IssuedTicket;
import com.sairo.be.global.security.TicketType;
import com.sairo.be.global.security.VerifiedTicket;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TextCipher;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class AccountMergeTicketService {

  public static final Duration VALIDITY = EmailVerificationService.TICKET_VALIDITY;

  public record MergeTicket(VerifiedTicket ticket, String providerKey, Long closingUserId) {}

  private final SignedTicketService tickets;
  private final TextCipher cipher;

  public AccountMergeTicketService(SignedTicketService tickets, TextCipher cipher) {
    this.tickets = tickets;
    this.cipher = cipher;
  }

  public IssuedTicket issue(
      HttpSession session, Long userId, String providerKey, Long closingUserId) {
    String subject =
        cipher.encrypt(String.join("\n", providerKey, closingUserId.toString(), bound(session)));
    return tickets.issue(TicketType.ACCOUNT_MERGE, subject, "KAKAO", userId, VALIDITY);
  }

  public MergeTicket verify(String token, HttpSession session, Long userId) {
    VerifiedTicket ticket = tickets.verify(token, TicketType.ACCOUNT_MERGE, "KAKAO");
    String[] parts = opened(ticket.subject()).split("\n", -1);
    if (!userId.equals(ticket.userId())
        || parts.length != 3
        || !HmacSupport.constantTimeEquals(bound(session), parts[2])) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    return new MergeTicket(ticket, parts[0], Long.valueOf(parts[1]));
  }

  public void consume(MergeTicket ticket) {
    tickets.consume(ticket.ticket());
  }

  private String opened(String subject) {
    try {
      return cipher.decrypt(subject);
    } catch (IllegalStateException | IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
  }

  private static String bound(HttpSession session) {
    return HmacSupport.sha256Hex(session.getId());
  }
}
