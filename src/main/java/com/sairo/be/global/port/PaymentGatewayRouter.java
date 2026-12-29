package com.sairo.be.global.port;

import com.sairo.be.global.port.PaymentGateway.ListedTransaction;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PgRoute.Decision;
import com.sairo.be.global.support.SecurityEventLog;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class PaymentGatewayRouter {

  private final List<PaymentGateway> gateways;
  private final boolean liveRoutingEnabled;
  private final boolean production;

  public PaymentGatewayRouter(List<PaymentGateway> gateways, boolean liveRoutingEnabled) {
    this(gateways, liveRoutingEnabled, false);
  }

  @Autowired
  public PaymentGatewayRouter(
      List<PaymentGateway> gateways,
      @Value("${sairo.toss.live-routing-enabled:false}") boolean liveRoutingEnabled,
      @Value("#{environment.acceptsProfiles(T(org.springframework.core.env.Profiles).of('prod'))}")
          boolean production) {
    this.gateways = List.copyOf(gateways);
    this.liveRoutingEnabled = liveRoutingEnabled;
    this.production = production;
  }

  public PgRoute forNewPayment() {
    List<PaymentGateway> live = byEnvironment(PgEnvironment.LIVE);
    List<PaymentGateway> test = byEnvironment(PgEnvironment.TEST);
    if (liveRoutingEnabled && !live.isEmpty()) {
      return live.size() == 1 ? matched(live.getFirst()) : PgRoute.blocked(Decision.NO_CREDENTIAL);
    }
    if (!production && test.size() == 1) {
      return matched(test.getFirst());
    }
    if (!live.isEmpty()) {
      return PgRoute.blocked(Decision.LIVE_NOT_ENABLED);
    }
    if (!test.isEmpty() && production) {
      return PgRoute.blocked(Decision.TEST_NOT_ALLOWED);
    }
    return PgRoute.blocked(Decision.NO_CREDENTIAL);
  }

  public PgRoute forRecorded(PgProvenance recorded, PgAccess access) {
    PgProvenance provenance = recorded == null ? PgProvenance.UNKNOWN : recorded;
    if (!provenance.isKnown()) {
      return legacy(access);
    }
    if (production && access == PgAccess.CHARGE && !provenance.isLive()) {
      boolean liveUsable = liveRoutingEnabled && byEnvironment(PgEnvironment.LIVE).size() == 1;
      return PgRoute.blocked(liveUsable ? Decision.MISMATCHED : Decision.TEST_NOT_ALLOWED);
    }
    List<PaymentGateway> matching =
        gateways.stream()
            .filter(gateway -> provenance.sameMerchantAs(provenanceOf(gateway)))
            .toList();
    if (matching.isEmpty()) {
      return PgRoute.blocked(Decision.MISMATCHED);
    }
    if (matching.size() > 1) {
      return PgRoute.blocked(Decision.NO_CREDENTIAL);
    }
    if (provenance.isLive() && access == PgAccess.CHARGE && !liveRoutingEnabled) {
      return PgRoute.blocked(Decision.LIVE_NOT_ENABLED);
    }
    PaymentGateway gateway = matching.getFirst();
    PgProvenance credential = provenanceOf(gateway);
    String merchant =
        provenance.merchantId() == null ? credential.merchantId() : provenance.merchantId();
    return new PgRoute(
        Decision.MATCHED,
        gateway,
        new PgProvenance(provenance.environment(), merchant, credential.credentialRef()));
  }

  public Optional<PgProvenance> findProvenance(Predicate<PgProvenance> sentWith) {
    List<PgProvenance> matching =
        gateways.stream()
            .map(PaymentGatewayRouter::provenanceOf)
            .filter(PgProvenance::isKnown)
            .filter(sentWith)
            .toList();
    return matching.size() == 1 ? Optional.of(matching.getFirst()) : Optional.empty();
  }

  public PaymentResult inquire(String orderId, PgProvenance recorded) {
    return inquire(orderId, recorded, null);
  }

  public PaymentResult inquire(String orderId, PgProvenance recorded, Long expectedAmount) {
    PgRoute route = forRecorded(recorded, PgAccess.READ);
    if (!route.isUsable()) {
      log.warn("결제 출처와 맞는 자격증명이 없어 주문 조회를 보내지 않습니다. reason={}", route.decision());
      return new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
    PaymentResult result =
        expectedAmount == null
            ? route.gateway().inquire(orderId)
            : route.gateway().inquire(orderId, expectedAmount);
    if (route.provenance().conflictsWithReportedMerchant(result.merchantId())) {
      log.error("주문 조회 응답의 상점이 기록된 결제 출처와 다릅니다. reason=merchant_mismatch");
      SecurityEventLog.of(SecurityEventLog.Type.PG_MERCHANT_MISMATCH).log();
      return new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null);
    }
    if (route.isLegacyRead() && result.status() != PaymentStatus.SUCCEEDED) {
      return new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null);
    }
    return result;
  }

  public TransactionSnapshot lookup(String orderId, PgProvenance recorded) {
    PgRoute route = forRecorded(recorded, PgAccess.READ);
    if (!route.isUsable()) {
      log.warn("결제 출처와 맞는 자격증명이 없어 거래 조회를 보내지 않습니다. reason={}", route.decision());
      return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
    }
    TransactionSnapshot snapshot = route.gateway().lookup(orderId);
    if (route.isLegacyRead() && snapshot.status() != PaymentStatus.SUCCEEDED) {
      return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
    }
    return snapshot;
  }

  public List<ListedTransaction> listTransactions(Instant from, Instant to) {
    List<ListedTransaction> all = null;
    for (PaymentGateway gateway : gateways) {
      List<ListedTransaction> listed = gateway.listTransactions(from, to);
      if (listed == null) {
        continue;
      }
      if (all == null) {
        all = new ArrayList<>();
      }
      all.addAll(listed);
    }
    return all;
  }

  private PgRoute legacy(PgAccess access) {
    if (access != PgAccess.READ) {
      return PgRoute.blocked(Decision.LEGACY_UNVERIFIED);
    }
    List<PaymentGateway> test = byEnvironment(PgEnvironment.TEST);
    if (test.size() != 1) {
      return PgRoute.blocked(Decision.LEGACY_UNVERIFIED);
    }
    return new PgRoute(Decision.LEGACY_UNVERIFIED_READ, test.getFirst(), PgProvenance.UNKNOWN);
  }

  private static PgRoute matched(PaymentGateway gateway) {
    return new PgRoute(Decision.MATCHED, gateway, provenanceOf(gateway));
  }

  private List<PaymentGateway> byEnvironment(PgEnvironment environment) {
    return gateways.stream()
        .filter(gateway -> provenanceOf(gateway).environment() == environment)
        .toList();
  }

  private static PgProvenance provenanceOf(PaymentGateway gateway) {
    PgProvenance provenance = gateway.provenance();
    return provenance == null ? PgProvenance.UNKNOWN : provenance;
  }
}
