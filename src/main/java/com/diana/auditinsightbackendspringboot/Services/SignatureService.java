package com.diana.auditinsightbackendspringboot.Services;

import com.diana.auditinsightbackendspringboot.DTOs.EvidenceSignaturesResponse;
import com.diana.auditinsightbackendspringboot.DTOs.GuestSignerRequest;
import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.RequestSignatureRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignEvidenceRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureRequestResponse;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureResponse;
import com.diana.auditinsightbackendspringboot.DTOs.SignaturePlacementRequest;
import com.diana.auditinsightbackendspringboot.Enum.AuditEventType;
import com.diana.auditinsightbackendspringboot.Enum.MemberStatus;
import com.diana.auditinsightbackendspringboot.Enum.Role;
import com.diana.auditinsightbackendspringboot.Enum.SignatureRequestStatus;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.ForbiddenException;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.InvalidRecord;
import com.diana.auditinsightbackendspringboot.Models.Evidence;
import com.diana.auditinsightbackendspringboot.Models.EvidenceSignature;
import com.diana.auditinsightbackendspringboot.Models.EvidenceSignaturePlacement;
import com.diana.auditinsightbackendspringboot.Models.Organisation;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import com.diana.auditinsightbackendspringboot.Models.User;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceRepository;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceSignaturePlacementRepository;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceSignatureRepository;
import com.diana.auditinsightbackendspringboot.Repositories.OrganisationMemberRepository;
import com.diana.auditinsightbackendspringboot.Repositories.OrganisationRepository;
import com.diana.auditinsightbackendspringboot.Repositories.SignatureRequestRepository;
import com.diana.auditinsightbackendspringboot.Repositories.UserRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Optional e-signatures on evidence documents. Signing is voluntary: any active member of the
 * evidence's organisation can sign it whether or not anyone asked them to. A signature request is
 * only a nudge to a specific member; signing a document you were asked about also closes the request.
 */
@Service
public class SignatureService {

    private static final String PNG_DATA_URL_PREFIX = "data:image/png;base64,";

    private final EvidenceRepository evidenceRepo;
    private final EvidenceSignatureRepository signatureRepo;
    private final SignatureRequestRepository requestRepo;
    private final OrganisationMemberRepository memberRepo;
    private final UserRepository userRepo;
    private final OrgAccessService orgAccessService;
    private final EmailService emailService;
    private final SignedVersionService signedVersionService;
    private final EvidenceSignaturePlacementRepository placementRepo;
    private final AuditTrailService auditTrail;
    private final SigningModeService signingMode;
    private final SigningVerificationService verification;
    private final OrganisationRepository orgRepo;

    public SignatureService(EvidenceRepository evidenceRepo,
                            EvidenceSignatureRepository signatureRepo,
                            SignatureRequestRepository requestRepo,
                            OrganisationMemberRepository memberRepo,
                            UserRepository userRepo,
                            OrgAccessService orgAccessService,
                            EmailService emailService,
                            SignedVersionService signedVersionService,
                            EvidenceSignaturePlacementRepository placementRepo,
                            AuditTrailService auditTrail,
                            SigningModeService signingMode,
                            SigningVerificationService verification,
                            OrganisationRepository orgRepo) {
        this.evidenceRepo = evidenceRepo;
        this.signatureRepo = signatureRepo;
        this.requestRepo = requestRepo;
        this.memberRepo = memberRepo;
        this.userRepo = userRepo;
        this.orgAccessService = orgAccessService;
        this.emailService = emailService;
        this.signedVersionService = signedVersionService;
        this.placementRepo = placementRepo;
        this.auditTrail = auditTrail;
        this.signingMode = signingMode;
        this.verification = verification;
        this.orgRepo = orgRepo;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private Mono<Evidence> findEvidence(UUID evidenceId) {
        return evidenceRepo.findById(evidenceId)
                .switchIfEmpty(Mono.error(new InvalidRecord("Evidence not found")));
    }

    // ── Sign (voluntary — no prior request needed) ────────────────────────────────

    public Mono<SignatureResponse> sign(String email, UUID evidenceId, SignEvidenceRequest body) {
        return sign(email, evidenceId, body, RequestMeta.NONE);
    }

    public Mono<SignatureResponse> sign(String email, UUID evidenceId, SignEvidenceRequest body, RequestMeta meta) {
        String typedName = body.getTypedName() == null || body.getTypedName().isBlank()
                ? null : body.getTypedName().trim();
        String fullName = blankToNull(body.getFullName());
        String title = blankToNull(body.getTitle());
        String image = body.getSignatureImage() == null || body.getSignatureImage().isBlank()
                ? null : body.getSignatureImage();
        if (image != null && !image.startsWith(PNG_DATA_URL_PREFIX)) {
            return Mono.error(new InvalidRecord("signatureImage must be a PNG data URL"));
        }
        List<SignaturePlacementRequest> placements = body.getPlacements() == null ? List.of() : body.getPlacements();
        String placementError = validatePlacements(placements, typedName, image);
        if (placementError != null) {
            return Mono.error(new InvalidRecord(placementError));
        }
        String baseSha256 = placements.isEmpty() ? null : body.getBaseSha256();

        return findEvidence(evidenceId).flatMap(ev ->
                orgAccessService.resolveGatedMember(ev.getOrganisationId(), email).flatMap(ctx -> {
                    User user = ctx.user();
                    if (!placements.isEmpty() && !signingMode.isPlaceable(ev)) {
                        return Mono.<SignatureResponse>error(new InvalidRecord("This document is signed with a "
                                + "signature certificate, so sign it without choosing a position"));
                    }
                    return signatureRepo.findByEvidenceIdAndSignerId(evidenceId, user.getId())
                            .flatMap(existing -> Mono.<SignatureResponse>error(
                                    new InvalidRecord("You have already signed this document")))
                            // Every signature needs a fresh emailed code for this document (email re-verification).
                            // The code is used up only if the signature is saved; otherwise it is given back.
                            .switchIfEmpty(Mono.defer(() -> verification.claim(user.getId(), evidenceId,
                                            body.getVerificationCode())
                                    .flatMap(verificationId -> persistSignature(ev, user, fullName, title, typedName,
                                                    image, placements, baseSha256, meta)
                                            .onErrorResume(e -> verification.release(verificationId)
                                                    .then(Mono.<SignatureResponse>error(e))))
                                    .flatMap(saved -> auditTrail.record(ev, AuditEventType.SIGNED, user, meta,
                                                    new AuditTrailService.Detail(null, baseSha256, describeSigning(
                                                            saved.getSignerName(), placements)
                                                            + "; email re-verified with a one-time code"))
                                            .thenReturn(saved))
                                    // Store the new signed version in the background; Preview/Download create it
                                    // on demand if this hasn't finished, so signing never waits on Cloudinary.
                                    .doOnNext(saved -> signedVersionService.createVersionAfterSigning(
                                            ev, saved.getId(), user.getId()))));
                }));
    }

    // ── Email re-verification before signing ─────────────────────────────────────

    /** Emails the logged-in member a one-time code that lets them sign this document once. */
    public Mono<SigningVerificationService.CodeSent> requestVerificationCode(String email, UUID evidenceId) {
        return findEvidence(evidenceId).flatMap(ev ->
                orgAccessService.resolveGatedMember(ev.getOrganisationId(), email).flatMap(ctx ->
                        signatureRepo.findByEvidenceIdAndSignerId(evidenceId, ctx.user().getId())
                                .flatMap(existing -> Mono.<SigningVerificationService.CodeSent>error(
                                        new InvalidRecord("You have already signed this document")))
                                .switchIfEmpty(Mono.defer(() -> verification.sendCode(ctx.user(), ev)))));
    }

    /** Audit text for a signature: who signed and where it was put. */
    static String describeSigning(String signerName, List<SignaturePlacementRequest> placements) {
        if (placements.isEmpty()) {
            return "Signed as " + signerName + "; signature added to the signature block";
        }
        String pages = placements.stream().map(p -> String.valueOf(p.getPageIndex() + 1)).distinct()
                .reduce((a, b) -> a + ", " + b).orElse("");
        return "Signed as " + signerName + "; placed " + placements.size()
                + (placements.size() == 1 ? " time" : " times") + " on page" + (pages.contains(",") ? "s " : " ") + pages;
    }

    /** Null when the placements are usable; otherwise the message to show. Field ranges are checked by @Valid. */
    static String validatePlacements(List<SignaturePlacementRequest> placements, String typedName, String image) {
        if (placements.isEmpty()) return null;
        if (typedName == null && image == null) {
            return "Draw or type your signature before placing it on the document";
        }
        for (SignaturePlacementRequest p : placements) {
            if (p.getPageIndex() == null || p.getX() == null || p.getY() == null
                    || p.getWidth() == null || p.getHeight() == null) {
                return "Each signature position needs a page, x, y, width and height";
            }
            if (p.getX() < 0 || p.getY() < 0 || p.getWidth() <= 0 || p.getHeight() <= 0
                    || p.getX() + p.getWidth() > 1.0001 || p.getY() + p.getHeight() > 1.0001) {
                return "A signature position must lie within the page";
            }
        }
        return null;
    }

    private Mono<SignatureResponse> persistSignature(Evidence ev, User user, String fullName, String title,
                                                     String typedName, String image,
                                                     List<SignaturePlacementRequest> placements, String baseSha256,
                                                     RequestMeta meta) {
        return requestRepo.findByEvidenceIdAndRequestedUserIdAndStatus(
                        ev.getId(), user.getId(), SignatureRequestStatus.PENDING)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(pending -> {
                    LocalDateTime now = LocalDateTime.now();
                    EvidenceSignature s = new EvidenceSignature();
                    s.setEvidenceId(ev.getId());
                    s.setOrganisationId(ev.getOrganisationId());
                    s.setSignerId(user.getId());
                    s.setSignerEmail(user.getUsername());
                    s.setSignerName(fullName != null ? fullName : user.getFullName());
                    s.setSignerTitle(title);
                    s.setTypedName(typedName);
                    s.setSignatureImage(image);
                    s.setSignedAt(now);
                    s.setRequestId(pending.map(SignatureRequest::getId).orElse(null));
                    s.setBaseSha256(baseSha256);
                    s.setSignerIp(meta.ip());
                    s.setSignerUserAgent(meta.userAgent());
                    return signatureRepo.save(s)
                            .flatMap(saved -> savePlacements(saved.getId(), placements, now).thenReturn(saved))
                            .flatMap(saved -> pending
                            .map(req -> {
                                req.setStatus(SignatureRequestStatus.SIGNED);
                                req.setRespondedAt(now);
                                return requestRepo.save(req).thenReturn(saved);
                            })
                            .orElseGet(() -> Mono.just(saved)));
                })
                .onErrorMap(DataIntegrityViolationException.class,
                        e -> new InvalidRecord("You have already signed this document"))
                .map(this::toResponse);
    }

    /**
     * Saves a guest's signature for their (already checked, still pending) request and marks the request SIGNED.
     * The signer is identified by the email the link was sent to; there is no user account.
     */
    Mono<SignatureResponse> persistGuestSignature(Evidence ev, SignatureRequest req, String fullName, String title,
                                                  String typedName, String image,
                                                  List<SignaturePlacementRequest> placements, String baseSha256,
                                                  RequestMeta meta) {
        LocalDateTime now = LocalDateTime.now();
        EvidenceSignature s = new EvidenceSignature();
        s.setEvidenceId(ev.getId());
        s.setOrganisationId(ev.getOrganisationId());
        s.setSignerId(null);
        s.setSignerEmail(req.getGuestEmail());
        s.setSignerName(fullName != null ? fullName : req.getRequestedUserName());
        s.setSignerTitle(title);
        s.setTypedName(typedName);
        s.setSignatureImage(image);
        s.setSignedAt(now);
        s.setRequestId(req.getId());
        s.setBaseSha256(baseSha256);
        s.setSignerIp(meta.ip());
        s.setSignerUserAgent(meta.userAgent());
        return signatureRepo.save(s)
                .flatMap(saved -> savePlacements(saved.getId(), placements, now).thenReturn(saved))
                .flatMap(saved -> {
                    req.setStatus(SignatureRequestStatus.SIGNED);
                    req.setRespondedAt(now);
                    return requestRepo.save(req).thenReturn(saved);
                })
                .onErrorMap(DataIntegrityViolationException.class,
                        e -> new InvalidRecord("You have already signed this document"))
                .map(this::toResponse);
    }

    private Mono<Void> savePlacements(UUID signatureId, List<SignaturePlacementRequest> placements, LocalDateTime now) {
        if (placements.isEmpty()) return Mono.empty();
        return placementRepo.saveAll(placements.stream().map(p -> {
            EvidenceSignaturePlacement e = new EvidenceSignaturePlacement();
            e.setSignatureId(signatureId);
            e.setPageIndex(p.getPageIndex());
            e.setX(fraction(p.getX()));
            e.setY(fraction(p.getY()));
            // Clamp tiny floating-point overshoots so the box never pokes past the page edge.
            e.setWidth(fraction(Math.min(p.getWidth(), 1.0 - p.getX())));
            e.setHeight(fraction(Math.min(p.getHeight(), 1.0 - p.getY())));
            e.setCreatedAt(now);
            return e;
        }).toList()).then();
    }

    private static BigDecimal fraction(double value) {
        return BigDecimal.valueOf(Math.max(0.0, Math.min(1.0, value))).setScale(6, RoundingMode.HALF_UP);
    }

    // ── Request signatures from other members ─────────────────────────────────────

    public Mono<List<SignatureRequestResponse>> requestSignatures(String email, UUID evidenceId,
                                                                  RequestSignatureRequest body) {
        return requestSignatures(email, evidenceId, body, RequestMeta.NONE);
    }

    public Mono<List<SignatureRequestResponse>> requestSignatures(String email, UUID evidenceId,
                                                                  RequestSignatureRequest body, RequestMeta meta) {
        List<GuestSignerRequest> guests = body.getGuests() == null ? List.of() : body.getGuests();
        return findEvidence(evidenceId).flatMap(ev ->
                orgAccessService.resolveGatedMember(ev.getOrganisationId(), email).flatMap(ctx ->
                        resolveTargetIds(body, !guests.isEmpty()).flatMap(ids -> splitGuests(ev, guests)
                                .flatMap(split -> {
                                    // A "guest" who is actually an active member gets a normal member request.
                                    ids.addAll(split.memberIds());
                                    Flux<SignatureRequest> members = Flux.fromIterable(ids)
                                            .concatMap(uid -> createRequest(ev, ctx.user(), uid, body.getMessage())
                                                    .flatMap(r -> auditTrail.record(ev, AuditEventType.SIGNATURE_REQUESTED,
                                                                    ctx.user(), meta, AuditTrailService.Detail.text(
                                                                            "Asked " + r.getRequestedUserName() + " to sign"))
                                                            .thenReturn(r)));
                                    Flux<SignatureRequest> outside = Flux.fromIterable(split.guests())
                                            .concatMap(g -> createGuestRequest(ev, ctx.user(), g, body.getMessage())
                                                    .flatMap(r -> auditTrail.record(ev, AuditEventType.SIGNATURE_REQUESTED,
                                                                    ctx.user(), meta, AuditTrailService.Detail.text(
                                                                            "Asked " + r.getGuestEmail()
                                                                                    + " (outside the organisation) to sign"))
                                                            .thenReturn(r)));
                                    return members.concatWith(outside)
                                            .map(r -> toResponse(r, ev.getDocumentName()))
                                            .collectList();
                                }))));
    }

    /** Merges the picked member ids with the typed emails (resolved to user ids), de-duplicated. */
    private Mono<LinkedHashSet<Long>> resolveTargetIds(RequestSignatureRequest body, boolean hasGuests) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (body.getUserIds() != null) ids.addAll(body.getUserIds());
        List<String> emails = body.getEmails() == null ? List.of() : body.getEmails();
        if (ids.isEmpty() && emails.isEmpty() && !hasGuests) {
            return Mono.error(new InvalidRecord(
                    "select at least one member or enter the email of someone outside the organisation"));
        }
        return Flux.fromIterable(new LinkedHashSet<>(emails))
                .concatMap(e -> userRepo.findByUsername(e.trim())
                        .switchIfEmpty(Mono.error(new InvalidRecord(
                                e.trim() + " is not a member of this organisation"))))
                .map(User::getId)
                .collectList()
                .map(resolved -> {
                    ids.addAll(resolved);
                    return ids;
                });
    }

    private Mono<SignatureRequest> createRequest(Evidence ev, User requester, Long targetId, String message) {
        if (targetId.equals(requester.getId())) {
            return Mono.error(new InvalidRecord("You cannot request your own signature; just sign the document"));
        }
        return memberRepo.findByOrganisationIdAndUserId(ev.getOrganisationId(), targetId)
                .switchIfEmpty(Mono.error(new InvalidRecord("User " + targetId + " is not a member of this organisation")))
                .flatMap(member -> member.getStatus() != MemberStatus.ACTIVE
                        ? Mono.<User>error(new InvalidRecord("User " + targetId + " is not an active member"))
                        : userRepo.findById(targetId))
                .switchIfEmpty(Mono.error(new InvalidRecord("User " + targetId + " not found")))
                .flatMap(target -> signatureRepo.findByEvidenceIdAndSignerId(ev.getId(), targetId)
                        .flatMap(s -> Mono.<SignatureRequest>error(
                                new InvalidRecord(target.getFullName() + " has already signed this document")))
                        .switchIfEmpty(Mono.defer(() -> requestRepo
                                .findByEvidenceIdAndRequestedUserIdAndStatus(ev.getId(), targetId, SignatureRequestStatus.PENDING)
                                .flatMap(r -> Mono.<SignatureRequest>error(new InvalidRecord(
                                        target.getFullName() + " has already been asked to sign this document")))
                                .switchIfEmpty(Mono.defer(() -> {
                                    SignatureRequest r = new SignatureRequest();
                                    r.setEvidenceId(ev.getId());
                                    r.setOrganisationId(ev.getOrganisationId());
                                    r.setRequestedBy(requester.getId());
                                    r.setRequestedByName(requester.getFullName());
                                    r.setRequestedUserId(targetId);
                                    r.setRequestedUserName(target.getFullName());
                                    r.setMessage(message == null || message.isBlank() ? null : message.trim());
                                    r.setStatus(SignatureRequestStatus.PENDING);
                                    r.setCreatedAt(LocalDateTime.now());
                                    return requestRepo.save(r).doOnSuccess(saved ->
                                            Mono.fromRunnable(() -> emailService.sendSignatureRequestEmail(
                                                            target.getUsername(), target.getFullName(),
                                                            requester.getFullName(), ev.getDocumentName(),
                                                            saved.getMessage()))
                                                    .subscribeOn(Schedulers.boundedElastic())
                                                    .subscribe());
                                })))));
    }

    // ── Guests (people outside the organisation) ───────────────────────────────────

    /** How long a guest signing link works. */
    public static final Duration GUEST_LINK_TTL = Duration.ofDays(14);

    private record GuestSplit(List<Long> memberIds, List<GuestSignerRequest> guests) {}

    /**
     * Separates typed guest emails that belong to an active member of this organisation (they get a member request
     * and sign in the app) from real outsiders. Duplicate emails are dropped.
     */
    private Mono<GuestSplit> splitGuests(Evidence ev, List<GuestSignerRequest> guests) {
        java.util.Map<String, GuestSignerRequest> unique = new java.util.LinkedHashMap<>();
        for (GuestSignerRequest g : guests) {
            if (g.getEmail() != null && !g.getEmail().isBlank()) {
                unique.putIfAbsent(g.getEmail().trim().toLowerCase(java.util.Locale.ROOT), g);
            }
        }
        return Flux.fromIterable(unique.entrySet())
                .concatMap(e -> userRepo.findByUsername(e.getKey())
                        .flatMap(u -> memberRepo.findByOrganisationIdAndUserId(ev.getOrganisationId(), u.getId())
                                .filter(m -> m.getStatus() == MemberStatus.ACTIVE)
                                .map(m -> java.util.Map.entry(e.getKey(), Optional.of(u.getId()))))
                        .defaultIfEmpty(java.util.Map.entry(e.getKey(), Optional.<Long>empty())))
                .collectList()
                .map(results -> {
                    List<Long> memberIds = new java.util.ArrayList<>();
                    List<GuestSignerRequest> outsiders = new java.util.ArrayList<>();
                    for (var r : results) {
                        if (r.getValue().isPresent()) {
                            memberIds.add(r.getValue().get());
                        } else {
                            GuestSignerRequest g = unique.get(r.getKey());
                            GuestSignerRequest clean = new GuestSignerRequest();
                            clean.setEmail(r.getKey());
                            clean.setName(blankToNull(g.getName()));
                            outsiders.add(clean);
                        }
                    }
                    return new GuestSplit(memberIds, outsiders);
                });
    }

    /** Creates a guest request with a fresh private link and emails the link to the guest. */
    private Mono<SignatureRequest> createGuestRequest(Evidence ev, User requester, GuestSignerRequest guest,
                                                      String message) {
        String guestEmail = guest.getEmail();
        if (guestEmail.equalsIgnoreCase(requester.getUsername())) {
            return Mono.error(new InvalidRecord("You cannot request your own signature; just sign the document"));
        }
        return signatureRepo.findGuestSignature(ev.getId(), guestEmail)
                .flatMap(s -> Mono.<SignatureRequest>error(
                        new InvalidRecord(guestEmail + " has already signed this document")))
                .switchIfEmpty(Mono.defer(() -> requestRepo.findPendingGuestRequest(ev.getId(), guestEmail)
                        .flatMap(r -> Mono.<SignatureRequest>error(new InvalidRecord(guestEmail
                                + " has already been asked to sign this document. Cancel that request to send a new link.")))
                        .switchIfEmpty(Mono.defer(() -> {
                            String token = GuestSigningTokens.newToken();
                            LocalDateTime now = LocalDateTime.now();
                            SignatureRequest r = new SignatureRequest();
                            r.setEvidenceId(ev.getId());
                            r.setOrganisationId(ev.getOrganisationId());
                            r.setRequestedBy(requester.getId());
                            r.setRequestedByName(requester.getFullName());
                            r.setRequestedUserName(guest.getName() != null ? guest.getName() : guestEmail);
                            r.setGuestEmail(guestEmail);
                            r.setGuestTokenHash(GuestSigningTokens.hash(token));
                            r.setExpiresAt(now.plus(GUEST_LINK_TTL));
                            r.setMessage(message == null || message.isBlank() ? null : message.trim());
                            r.setStatus(SignatureRequestStatus.PENDING);
                            r.setCreatedAt(now);
                            return requestRepo.save(r)
                                    .onErrorMap(DataIntegrityViolationException.class, e -> new InvalidRecord(
                                            guestEmail + " has already been asked to sign this document"))
                                    .flatMap(saved -> orgRepo.findById(ev.getOrganisationId())
                                            .map(Organisation::getName)
                                            .defaultIfEmpty("their organisation")
                                            .doOnNext(orgName -> Mono.fromRunnable(() ->
                                                            emailService.sendGuestSignatureRequestEmail(guestEmail,
                                                                    guest.getName(), requester.getFullName(), orgName,
                                                                    ev.getDocumentName(), saved.getMessage(), token,
                                                                    saved.getExpiresAt()))
                                                    .subscribeOn(Schedulers.boundedElastic())
                                                    .subscribe())
                                            .thenReturn(saved));
                        }))));
    }

    // ── Read ──────────────────────────────────────────────────────────────────────

    public Mono<EvidenceSignaturesResponse> list(String email, UUID evidenceId) {
        return findEvidence(evidenceId).flatMap(ev ->
                orgAccessService.resolveGatedMember(ev.getOrganisationId(), email).flatMap(ctx ->
                        Mono.zip(
                                signatureRepo.findAllByEvidenceIdOrderBySignedAtAsc(evidenceId)
                                        .map(this::toResponse).collectList(),
                                requestRepo.findAllByEvidenceIdAndStatus(evidenceId, SignatureRequestStatus.PENDING)
                                        .map(r -> toResponse(r, ev.getDocumentName())).collectList())
                                .map(t -> {
                                    Long me = ctx.user().getId();
                                    boolean owner = ctx.role() == Role.CLIENT;
                                    t.getT2().forEach(r -> r.setCancellable(owner || me.equals(r.getRequestedBy())));
                                    boolean signedByMe = t.getT1().stream().anyMatch(s -> me.equals(s.getSignerId()));
                                    SignatureRequestResponse mine = t.getT2().stream()
                                            .filter(r -> me.equals(r.getRequestedUserId()))
                                            .findFirst().orElse(null);
                                    return new EvidenceSignaturesResponse(t.getT1(), t.getT2(), signedByMe, mine);
                                })));
    }

    /** Signature requests addressed to the caller that are still waiting. */
    public Flux<SignatureRequestResponse> pendingForMe(String email) {
        return userRepo.findByUsername(email)
                .switchIfEmpty(Mono.error(new InvalidRecord("User not found")))
                .flatMapMany(user -> requestRepo.findAllByRequestedUserIdAndStatusOrderByCreatedAtDesc(
                        user.getId(), SignatureRequestStatus.PENDING))
                .concatMap(r -> evidenceRepo.findById(r.getEvidenceId())
                        .map(Evidence::getDocumentName)
                        .defaultIfEmpty("Document")
                        .map(name -> toResponse(r, name)));
    }

    // ── Decline ───────────────────────────────────────────────────────────────────

    public Mono<SignatureRequestResponse> decline(String email, UUID requestId) {
        return decline(email, requestId, RequestMeta.NONE);
    }

    public Mono<SignatureRequestResponse> decline(String email, UUID requestId, RequestMeta meta) {
        return userRepo.findByUsername(email)
                .switchIfEmpty(Mono.error(new InvalidRecord("User not found")))
                .flatMap(user -> requestRepo.findById(requestId)
                        .switchIfEmpty(Mono.error(new InvalidRecord("Signature request not found")))
                        .flatMap(req -> {
                            if (!user.getId().equals(req.getRequestedUserId())) {
                                return Mono.error(new ForbiddenException("This signature request is not addressed to you"));
                            }
                            if (req.getStatus() != SignatureRequestStatus.PENDING) {
                                return Mono.error(new InvalidRecord("This request has already been " + req.getStatus().name().toLowerCase()));
                            }
                            req.setStatus(SignatureRequestStatus.DECLINED);
                            req.setRespondedAt(LocalDateTime.now());
                            return requestRepo.save(req).flatMap(saved -> evidenceRepo.findById(saved.getEvidenceId())
                                    .flatMap(ev -> auditTrail.record(ev, AuditEventType.SIGNATURE_DECLINED, user, meta,
                                            AuditTrailService.Detail.text("Declined the request from "
                                                    + saved.getRequestedByName())))
                                    .thenReturn(saved));
                        }))
                .flatMap(saved -> evidenceRepo.findById(saved.getEvidenceId())
                        .map(Evidence::getDocumentName)
                        .defaultIfEmpty("Document")
                        .map(name -> toResponse(saved, name)));
    }

    // ── Cancel (withdraw a request that hasn't been answered) ───────────────────────

    /**
     * Withdraws a pending request. The member who sent it or the organisation owner may do this; a guest's link
     * stops working at once.
     */
    public Mono<SignatureRequestResponse> cancel(String email, UUID requestId, RequestMeta meta) {
        return requestRepo.findById(requestId)
                .switchIfEmpty(Mono.error(new InvalidRecord("Signature request not found")))
                .flatMap(req -> orgAccessService.resolveActiveMember(req.getOrganisationId(), email)
                        .flatMap(ctx -> {
                            boolean sender = ctx.user().getId().equals(req.getRequestedBy());
                            if (!sender && ctx.role() != Role.CLIENT) {
                                return Mono.<SignatureRequest>error(new ForbiddenException(
                                        "Only the person who sent this request or the organisation owner can cancel it"));
                            }
                            if (req.getStatus() != SignatureRequestStatus.PENDING) {
                                return Mono.<SignatureRequest>error(new InvalidRecord(
                                        "This request has already been " + req.getStatus().name().toLowerCase()));
                            }
                            req.setStatus(SignatureRequestStatus.CANCELLED);
                            req.setRespondedAt(LocalDateTime.now());
                            String who = req.isGuest() ? req.getGuestEmail() : req.getRequestedUserName();
                            return requestRepo.save(req).flatMap(saved -> evidenceRepo.findById(saved.getEvidenceId())
                                    .flatMap(ev -> auditTrail.record(ev, AuditEventType.SIGNATURE_REQUEST_CANCELLED,
                                            ctx.user(), meta, AuditTrailService.Detail.text(
                                                    "Cancelled the signature request to " + who)))
                                    .thenReturn(saved));
                        }))
                .flatMap(saved -> evidenceRepo.findById(saved.getEvidenceId())
                        .map(Evidence::getDocumentName)
                        .defaultIfEmpty("Document")
                        .map(name -> toResponse(saved, name)));
    }

    // ── Mapping ───────────────────────────────────────────────────────────────────

    private SignatureResponse toResponse(EvidenceSignature s) {
        SignatureResponse r = new SignatureResponse();
        r.setId(s.getId());
        r.setEvidenceId(s.getEvidenceId());
        r.setSignerId(s.getSignerId());
        r.setSignerName(s.getSignerName());
        r.setSignerTitle(s.getSignerTitle());
        r.setTypedName(s.getTypedName());
        r.setSignatureImage(s.getSignatureImage());
        r.setSignedAt(s.getSignedAt());
        r.setRequested(s.getRequestId() != null);
        r.setGuest(s.getSignerId() == null);
        r.setSignerEmail(s.getSignerEmail());
        return r;
    }

    private SignatureRequestResponse toResponse(SignatureRequest q, String documentName) {
        SignatureRequestResponse r = new SignatureRequestResponse();
        r.setId(q.getId());
        r.setEvidenceId(q.getEvidenceId());
        r.setDocumentName(documentName);
        r.setOrganisationId(q.getOrganisationId());
        r.setRequestedBy(q.getRequestedBy());
        r.setRequestedByName(q.getRequestedByName());
        r.setRequestedUserId(q.getRequestedUserId());
        r.setRequestedUserName(q.getRequestedUserName());
        r.setMessage(q.getMessage());
        r.setStatus(q.getStatus());
        r.setCreatedAt(q.getCreatedAt());
        r.setRespondedAt(q.getRespondedAt());
        r.setGuest(q.isGuest());
        r.setGuestEmail(q.getGuestEmail());
        r.setExpiresAt(q.getExpiresAt());
        return r;
    }
}
