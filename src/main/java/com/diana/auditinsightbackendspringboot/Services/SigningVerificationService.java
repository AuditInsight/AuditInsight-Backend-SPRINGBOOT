package com.diana.auditinsightbackendspringboot.Services;

import com.diana.auditinsightbackendspringboot.Exceptions.Custom.InvalidRecord;
import com.diana.auditinsightbackendspringboot.Models.Evidence;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import com.diana.auditinsightbackendspringboot.Models.SigningVerification;
import com.diana.auditinsightbackendspringboot.Models.User;
import com.diana.auditinsightbackendspringboot.Repositories.SigningVerificationRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Email re-verification before signing: every signature needs a fresh one-time code that was emailed to the
 * signer for that specific document. This proves the person signing still controls the account's email address,
 * not just a logged-in browser session.
 */
@Service
public class SigningVerificationService {

    static final Duration CODE_TTL = Duration.ofMinutes(10);
    static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    static final int MAX_ATTEMPTS = 5;
    static final int MAX_CODES_PER_HOUR = 10;

    private final SigningVerificationRepository repo;
    private final EmailService emailService;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public SigningVerificationService(SigningVerificationRepository repo, EmailService emailService) {
        this(repo, emailService, Clock.systemDefaultZone());
    }

    SigningVerificationService(SigningVerificationRepository repo, EmailService emailService, Clock clock) {
        this.repo = repo;
        this.emailService = emailService;
        this.clock = clock;
    }

    /** What the app shows after a code is sent. */
    public record CodeSent(String message, String sentTo, long expiresInSeconds, long resendAfterSeconds) {}

    /** Creates a new code for this user and document and emails it. Any earlier code for the document stops working. */
    public Mono<CodeSent> sendCode(User user, Evidence evidence) {
        return issue(
                repo.findFirstByUserIdAndEvidenceIdOrderByCreatedAtDesc(user.getId(), evidence.getId()),
                since -> repo.countByUserIdAndCreatedAtAfter(user.getId(), since),
                (v, code) -> {
                    v.setUserId(user.getId());
                    v.setEvidenceId(evidence.getId());
                    v.setCodeHash(hash(user.getId(), evidence.getId(), code));
                },
                code -> emailService.sendSigningVerificationEmail(
                        user.getUsername(), user.getFullName(), evidence.getDocumentName(), code),
                user.getUsername());
    }

    /**
     * Creates a new code for a guest's signing request and emails it to the address the link was sent to. Any
     * earlier code for the request stops working.
     */
    public Mono<CodeSent> sendGuestCode(SignatureRequest request, Evidence evidence) {
        return issue(
                repo.findFirstBySignatureRequestIdOrderByCreatedAtDesc(request.getId()),
                since -> repo.countBySignatureRequestIdAndCreatedAtAfter(request.getId(), since),
                (v, code) -> {
                    v.setSignatureRequestId(request.getId());
                    v.setEvidenceId(evidence.getId());
                    v.setCodeHash(guestHash(request.getId(), evidence.getId(), code));
                },
                code -> emailService.sendGuestSigningCodeEmail(
                        request.getGuestEmail(), evidence.getDocumentName(), code),
                request.getGuestEmail());
    }

    private Mono<CodeSent> issue(Mono<SigningVerification> latest,
                                 java.util.function.Function<LocalDateTime, Mono<Long>> sentSince,
                                 java.util.function.BiConsumer<SigningVerification, String> owner,
                                 java.util.function.Consumer<String> sendEmail,
                                 String sentTo) {
        LocalDateTime now = LocalDateTime.now(clock);
        return latest
                .filter(last -> last.getCreatedAt().isAfter(now.minus(RESEND_COOLDOWN)))
                .flatMap(last -> {
                    long wait = Math.max(1, Duration.between(now, last.getCreatedAt().plus(RESEND_COOLDOWN)).toSeconds());
                    return Mono.<CodeSent>error(new InvalidRecord(
                            "A code was just sent. Please wait " + wait + " seconds before asking for another."));
                })
                .switchIfEmpty(Mono.defer(() -> sentSince.apply(now.minusHours(1))
                        .flatMap(count -> {
                            if (count >= MAX_CODES_PER_HOUR) {
                                return Mono.error(new InvalidRecord(
                                        "Too many verification codes requested. Please try again later."));
                            }
                            String code = String.format("%06d", random.nextInt(1_000_000));
                            SigningVerification v = new SigningVerification();
                            owner.accept(v, code);
                            v.setAttempts(0);
                            v.setCreatedAt(now);
                            v.setExpiresAt(now.plus(CODE_TTL));
                            return repo.save(v)
                                    .then(Mono.fromRunnable(() -> sendEmail.accept(code))
                                            .subscribeOn(Schedulers.boundedElastic()))
                                    .thenReturn(new CodeSent("A verification code has been sent to your email.",
                                            maskEmail(sentTo), CODE_TTL.toSeconds(), RESEND_COOLDOWN.toSeconds()));
                        })));
    }

    /**
     * Checks the code and marks it used, returning the code's id so it can be {@link #release released} if the
     * signature then fails to save. Wrong codes count towards {@link #MAX_ATTEMPTS}.
     */
    public Mono<UUID> claim(Long userId, UUID evidenceId, String code) {
        return check(code, () -> repo.findFirstByUserIdAndEvidenceIdOrderByCreatedAtDesc(userId, evidenceId),
                entered -> hash(userId, evidenceId, entered));
    }

    /** As {@link #claim}, for the code sent to a guest for their signing request. */
    public Mono<UUID> claimGuest(UUID requestId, UUID evidenceId, String code) {
        return check(code, () -> repo.findFirstBySignatureRequestIdOrderByCreatedAtDesc(requestId)
                        .filter(v -> evidenceId.equals(v.getEvidenceId())),
                entered -> guestHash(requestId, evidenceId, entered));
    }

    private Mono<UUID> check(String code, java.util.function.Supplier<Mono<SigningVerification>> latest,
                             java.util.function.Function<String, String> hashOf) {
        if (code == null || !code.trim().matches("\\d{6}")) {
            return Mono.<UUID>error(new InvalidRecord(
                    "Enter the 6-digit verification code sent to your email before signing."));
        }
        String entered = code.trim();
        LocalDateTime now = LocalDateTime.now(clock);
        return latest.get()
                .switchIfEmpty(Mono.error(new InvalidRecord(
                        "No verification code was requested for this document. Request a code first.")))
                .flatMap(v -> {
                    if (v.getConsumedAt() != null) {
                        return Mono.<UUID>error(new InvalidRecord("This code has already been used. Request a new code."));
                    }
                    if (v.getExpiresAt().isBefore(now)) {
                        return Mono.<UUID>error(new InvalidRecord("This code has expired. Request a new code."));
                    }
                    if (v.getAttempts() >= MAX_ATTEMPTS) {
                        return Mono.<UUID>error(new InvalidRecord("Too many incorrect attempts. Request a new code."));
                    }
                    if (!MessageDigest.isEqual(
                            hashOf.apply(entered).getBytes(StandardCharsets.US_ASCII),
                            v.getCodeHash().getBytes(StandardCharsets.US_ASCII))) {
                        int left = MAX_ATTEMPTS - v.getAttempts() - 1;
                        return repo.incrementAttempts(v.getId()).then(Mono.<UUID>error(new InvalidRecord(left > 0
                                ? "Incorrect code. " + left + (left == 1 ? " attempt" : " attempts") + " left."
                                : "Incorrect code. Request a new code.")));
                    }
                    return repo.consumeIfUnused(v.getId(), now).flatMap(updated -> updated == 1
                            ? Mono.just(v.getId())
                            : Mono.<UUID>error(new InvalidRecord("This code has already been used. Request a new code.")));
                });
    }

    /** Makes a claimed code usable again (the signature it was claimed for was not saved). */
    public Mono<Void> release(UUID verificationId) {
        return repo.release(verificationId).then();
    }

    static String hash(Long userId, UUID evidenceId, String code) {
        return sha256(userId + ":" + evidenceId + ":" + code);
    }

    /** Guest codes are hashed with the request id (and a prefix, so they can never collide with member codes). */
    static String guestHash(UUID requestId, UUID evidenceId, String code) {
        return sha256("guest:" + requestId + ":" + evidenceId + ":" + code);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** j***@example.com — enough for the user to recognise the inbox without echoing the full address. */
    static String maskEmail(String email) {
        if (email == null) return "";
        int at = email.indexOf('@');
        if (at <= 0) return email;
        return email.charAt(0) + "***" + email.substring(at);
    }
}
