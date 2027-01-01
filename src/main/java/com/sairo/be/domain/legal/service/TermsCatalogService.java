package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.entity.TermsCatalog;
import com.sairo.be.domain.legal.entity.TermsCatalogId;
import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class TermsCatalogService {
  public static final Duration TOS_12_NOTICE_LEAD = Duration.ofMinutes(40);

  private final TermsCatalogRepository termsCatalogRepository;
  private final Clock clock;
  private final boolean tos12PublicationEnabled;

  public TermsCatalogService(
      TermsCatalogRepository termsCatalogRepository,
      Clock clock,
      @Value("${sairo.legal.tos-12-publication-enabled:false}") boolean tos12PublicationEnabled) {
    this.termsCatalogRepository = termsCatalogRepository;
    this.clock = clock;
    this.tos12PublicationEnabled = tos12PublicationEnabled;
  }

  public List<TermsVersionView> findInForce(TermsDisplayContext context) {
    return termsCatalogRepository.findInForce(context, clock.instant()).stream()
        .flatMap(terms -> publishedVersion(terms).stream())
        .map(TermsVersionView::from)
        .toList();
  }

  public Optional<TermsVersionView> findInForceByCode(String termsCode) {
    return termsCatalogRepository
        .findInForceByCode(termsCode, clock.instant())
        .flatMap(this::publishedVersion)
        .map(TermsVersionView::from);
  }

  private Optional<TermsCatalog> publishedVersion(TermsCatalog terms) {
    if (publicationApproved(terms)) {
      return Optional.of(terms);
    }
    Instant now = clock.instant();
    return termsCatalogRepository
        .findByTermsCodeOrderByEffectiveAtAsc(terms.getTermsCode())
        .reversed()
        .stream()
        .filter(version -> !version.getEffectiveAt().isAfter(now))
        .filter(this::publicationApproved)
        .findFirst();
  }

  private boolean publicationApproved(TermsCatalog terms) {
    if (!"TOS".equals(terms.getTermsCode()) || !"1.2".equals(terms.getTermsVersion())) {
      return true;
    }
    Instant effectiveAt = terms.getEffectiveAt();
    return tos12PublicationEnabled
        && termsCatalogRepository.tos12NoticesCompleted(
            TimeRules.displayDate(effectiveAt).toString(),
            effectiveAt.minus(TOS_12_NOTICE_LEAD),
            effectiveAt);
  }

  public Optional<TermsVersionView> findVersion(String termsCode, String version) {
    return termsCatalogRepository
        .findById(new TermsCatalogId(termsCode, version))
        .map(TermsVersionView::from);
  }

  /**
   * 예전 버전에 받은 동의가 지금도 유효한지 본다. 동의한 버전이 시행된 뒤 지금까지 시행된 버전 가운데 재동의가 필요한 버전이 하나도 없으면 유효하다. 버전 순서는 시행
   * 시각으로 정하고 아직 시행 전인 버전은 보지 않는다. 동의한 버전이 목록에 없거나 아직 시행 전이면 유효하지 않다.
   */
  public boolean isAgreementCurrent(String termsCode, String agreedVersion) {
    if (agreedVersion == null) {
      return false;
    }
    Instant now = clock.instant();
    List<TermsCatalog> versions =
        termsCatalogRepository.findByTermsCodeOrderByEffectiveAtAsc(termsCode);
    Optional<TermsCatalog> agreed =
        versions.stream()
            .filter(version -> version.getTermsVersion().equals(agreedVersion))
            .findFirst();
    if (agreed.isEmpty()
        || agreed.get().getEffectiveAt().isAfter(now)
        || !publicationApproved(agreed.get())) {
      return false;
    }
    Instant agreedEffectiveAt = agreed.get().getEffectiveAt();
    return versions.stream()
        .filter(version -> version.getEffectiveAt().isAfter(agreedEffectiveAt))
        .filter(version -> !version.getEffectiveAt().isAfter(now))
        .noneMatch(TermsCatalog::isReconsentRequired);
  }

  public Optional<Instant> nextReconsentRequiredAt(String termsCode) {
    Instant now = clock.instant();
    return termsCatalogRepository.findByTermsCodeOrderByEffectiveAtAsc(termsCode).stream()
        .filter(TermsCatalog::isReconsentRequired)
        .map(TermsCatalog::getEffectiveAt)
        .filter(effectiveAt -> effectiveAt.isAfter(now))
        .findFirst();
  }

  public List<TermsVersionView> findReconsentCandidates() {
    return findInForce(TermsDisplayContext.SIGNUP).stream()
        .filter(TermsVersionView::reconsentRequired)
        .toList();
  }
}
