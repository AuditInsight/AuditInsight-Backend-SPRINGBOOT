package com.diana.auditinsightbackendspringboot.Services;

import com.diana.auditinsightbackendspringboot.DTOs.GuestSigningView;
import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.SignEvidenceRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureResponse;
import com.diana.auditinsightbackendspringboot.DTOs.SignaturePlacementRequest;
import com.diana.auditinsightbackendspringboot.Enum.AuditEventType;
import com.diana.auditinsightbackendspringboot.Enum.SignatureRequestStatus;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.InvalidRecord;
import com.diana.auditinsightbackendspringboot.Models.Evidence;
import com.diana.auditinsightbackendspringboot.Models.Organisation;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceRepository;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceSignatureRepository;
import com.diana.auditinsightbackendspringboot.Repositories.OrganisationRepository;
import com.diana.auditinsightbackendspringboot.Repositories.SignatureRequestRepository;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Signing by people outside the organisation. A guest has no account: their signing link carries a secret token,
 * and before signing they confirm the email the link was sent to with a one-time code. A guest can see and sign
 * only the one document their link is for, and only while the request is pending, the link has not expired, and the
 * organisation has access to the platform.
 */
@Service
public class GuestSigningService {

    static final String LINK_NOT_FOUND = "This signing link is not valid. Please check the link in your email.";

    private final SignatureRequestRepository requestRepo;
    private final EvidenceRepository evidenceRepo;
    private final EvidenceSignatureRepository signatureRepo;
    private final OrganisationRepository orgRepo;
    private final EntitlementService entitlementService;
    private final SignatureService signatureService;
    private final SigningVerificationService verification;
    private final SignedVersionService signedVersionService;
    private final SigningModeService signingMode;
    private final AuditTrailService auditTrail;

    public GuestSigningService(SignatureRequestRepository requestRepo,
                               EvidenceRepository evidenceRepo,
                               EvidenceSignatureRepository signatureRepo,
                               OrganisationRepository orgRepo,
                               EntitlementService entitlementService,
                               SignatureService signatureService,
                               SigningVerificationService verification,
                               SignedVersionService signedVersionService,
                               SigningModeService signingMode,
                               AuditTrailService auditTrail) {
        this.requestRepo = requestRepo;
        this.evidenceRepo = evidenceRepo;
        this.signatureRepo = signatureRepo;
        this.orgRepo = orgRepo;
        this.entitlementService = entitlementService;
        this.signatureService = signatureService;
        this.verification = verification;
        this.signedVersionService = signedVersionService;
        this.signingMode = signingMode;
        this.auditTrail = auditTrail;
    }

    /** A guest request and its document, found from the link's token. */
    record Link(SignatureRequest request, Evidence evidence) {
    }

    /** Finds the request behind a link. Every kind of bad token gets the same answer, so tokens can't be probed. */
    Mono<Link> resolve(String token) {
        if (!GuestSigningTokens.looksValid(token)) {
            return Mono.error(new InvalidRecord(LINK_NOT_FOUND));
        }
        return requestRepo.findByGuestTokenHash(GuestSigningTokens.hash(token))
                .filter(SignatureRequest::isGuest)
                .switchIfEmpty(Mono.error(new InvalidRecord(LINK_NOT_FOUND)))
                .flatMap(req -> evidenceRepo.findById(req.getEvidenceId())
                        .switchIfEmpty(Mono.error(new InvalidRecord(LINK_NOT_FOUND)))
                        .map(ev -> new Link(req, ev)));
    }

    /** PENDING, SIGNED, DECLINED, CANCELLED or EXPIRED, from the request alone. */
    static String stateOf(SignatureRequest req, LocalDateTime now) {
        if (req.getStatus() == SignatureRequestStatus.PENDING
                && req.getExpiresAt() != null && !req.getExpiresAt().isAfter(now)) {
            return "EXPIRED";
        }
        return req.getStatus().name();
    }

    /** The request is still open: pending, not expired, and the organisation has platform access. */
    private Mono<Link> requireOpen(Link link) {
        String state = stateOf(link.request(), LocalDateTime.now());
        switch (state) {
            case "SIGNED":
                return Mono.error(new InvalidRecord("You have already signed this document."));
            case "DECLINED":
                return Mono.error(new InvalidRecord("You declined this signature request."));
            case "CANCELLED":
                return Mono.error(new InvalidRecord("This signature request was cancelled by the sender."));
            case "EXPIRED":
                return Mono.error(new InvalidRecord(
                        "This signing link has expired. Ask the sender to send you a new one."));
            default:
                break;
        }
        return entitlementService.resolve(link.evidence().getOrganisationId())
                .flatMap(ent -> ent.hasAccess()
                        ? Mono.just(link)
                        : Mono.error(new InvalidRecord("This document can't be signed right now. "
                                + "Please contact the person who sent you the request.")));
    }

    // ── View ──────────────────────────────────────────────────────────────────────

    /** What the signing page shows. Opening a pending link is recorded in the document's activity history. */
    public Mono<GuestSigningView> view(String token, RequestMeta meta) {
        return resolve(token).flatMap(link -> {
            SignatureRequest req = link.request();
            Evidence ev = link.evidence();
            String state = stateOf(req, LocalDateTime.now());
            Mono<String> effectiveState = "PENDING".equals(state)
                    ? entitlementService.resolve(ev.getOrganisationId())
                            .map(ent -> ent.hasAccess() ? state : "UNAVAILABLE")
                    : Mono.just(state);
            return Mono.zip(effectiveState,
                            orgRepo.findById(ev.getOrganisationId()).map(Organisation::getName).defaultIfEmpty(""))
                    .flatMap(t -> {
                        GuestSigningView view = new GuestSigningView(ev.getDocumentName(), ev.getFileType(),
                                t.getT2(), req.getRequestedByName(), req.getMessage(), req.getGuestEmail(),
                                req.getGuestEmail().equals(req.getRequestedUserName()) ? null : req.getRequestedUserName(),
                                t.getT1(), req.getExpiresAt(), req.getRespondedAt(), signingMode.isPlaceable(ev));
                        Mono<Void> logged = "PENDING".equals(t.getT1())
                                ? auditTrail.recordGuest(ev, AuditEventType.GUEST_LINK_OPENED,
                                        view.guestName(), req.getGuestEmail(), meta,
                                        AuditTrailService.Detail.text("Opened the signing link"))
                                : Mono.empty();
                        return logged.thenReturn(view);
                    });
        });
    }

    /** The PDF to place a signature on (pending requests only). */
    public Mono<SignedVersionService.ServedVersion> signingDocument(String token) {
        return resolve(token).flatMap(this::requireOpen)
                .flatMap(link -> signedVersionService.signingBaseForGuest(link.evidence()));
    }

    /** The signed copy, for a guest who has signed. */
    public Mono<SignedVersionService.ServedVersion> signedCopy(String token, RequestMeta meta) {
        return resolve(token).flatMap(link -> {
            if (link.request().getStatus() != SignatureRequestStatus.SIGNED) {
                return Mono.error(new InvalidRecord("The signed copy is available after you sign."));
            }
            return signedVersionService.signedCopyForGuest(link.evidence())
                    .flatMap(served -> auditTrail.recordGuest(link.evidence(), AuditEventType.SIGNED_COPY_ACCESSED,
                                    null, link.request().getGuestEmail(), meta,
                                    new AuditTrailService.Detail(served.versionNo(), served.sha256(),
                                            "Downloaded the signed copy"))
                            .thenReturn(served));
        });
    }

    // ── Code, sign, decline ───────────────────────────────────────────────────────

    /** Emails the guest a one-time code for this document. */
    public Mono<SigningVerificationService.CodeSent> sendCode(String token) {
        return resolve(token).flatMap(this::requireOpen)
                .flatMap(link -> verification.sendGuestCode(link.request(), link.evidence()));
    }

    /** Signs the document as the guest, after checking their one-time code. */
    public Mono<SignatureResponse> sign(String token, SignEvidenceRequest body, RequestMeta meta) {
        String typedName = blankToNull(body.getTypedName());
        String fullName = blankToNull(body.getFullName());
        String title = blankToNull(body.getTitle());
        String image = blankToNull(body.getSignatureImage());
        if (image != null && !image.startsWith("data:image/png;base64,")) {
            return Mono.error(new InvalidRecord("signatureImage must be a PNG data URL"));
        }
        if (typedName == null && image == null) {
            return Mono.error(new InvalidRecord("Draw or type your signature before signing"));
        }
        List<SignaturePlacementRequest> placements = body.getPlacements() == null ? List.of() : body.getPlacements();
        String placementError = SignatureService.validatePlacements(placements, typedName, image);
        if (placementError != null) {
            return Mono.error(new InvalidRecord(placementError));
        }
        String baseSha256 = placements.isEmpty() ? null : body.getBaseSha256();

        return resolve(token).flatMap(this::requireOpen).flatMap(link -> {
            SignatureRequest req = link.request();
            Evidence ev = link.evidence();
            if (!placements.isEmpty() && !signingMode.isPlaceable(ev)) {
                return Mono.<SignatureResponse>error(new InvalidRecord("This document is signed with a "
                        + "signature certificate, so sign it without choosing a position"));
            }
            return signatureRepo.findGuestSignature(ev.getId(), req.getGuestEmail())
                    .flatMap(existing -> Mono.<SignatureResponse>error(
                            new InvalidRecord("You have already signed this document")))
                    .switchIfEmpty(Mono.defer(() -> verification.claimGuest(req.getId(), ev.getId(),
                                    body.getVerificationCode())
                            .flatMap(codeId -> signatureService.persistGuestSignature(ev, req, fullName, title,
                                            typedName, image, placements, baseSha256, meta)
                                    .onErrorResume(e -> verification.release(codeId)
                                            .then(Mono.<SignatureResponse>error(e))))
                            .flatMap(saved -> auditTrail.recordGuest(ev, AuditEventType.SIGNED, saved.getSignerName(),
                                            req.getGuestEmail(), meta, new AuditTrailService.Detail(null, baseSha256,
                                                    SignatureService.describeSigning(saved.getSignerName(), placements)
                                                            + "; signed from a guest link; email verified with a one-time code"))
                                    .thenReturn(saved))
                            .doOnNext(saved -> signedVersionService.createVersionAfterSigning(ev, saved.getId(), null))));
        });
    }

    /** The guest declines to sign. The link then only shows that they declined. */
    public Mono<GuestSigningView> decline(String token, RequestMeta meta) {
        return resolve(token).flatMap(link -> {
            SignatureRequest req = link.request();
            if (!"PENDING".equals(stateOf(req, LocalDateTime.now()))) {
                return requireOpen(link).then(Mono.empty());
            }
            req.setStatus(SignatureRequestStatus.DECLINED);
            req.setRespondedAt(LocalDateTime.now());
            return requestRepo.save(req)
                    .flatMap(saved -> auditTrail.recordGuest(link.evidence(), AuditEventType.SIGNATURE_DECLINED,
                            null, req.getGuestEmail(), meta,
                            AuditTrailService.Detail.text("Declined the request from " + req.getRequestedByName())))
                    .then(view(token, RequestMeta.NONE));
        });
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
