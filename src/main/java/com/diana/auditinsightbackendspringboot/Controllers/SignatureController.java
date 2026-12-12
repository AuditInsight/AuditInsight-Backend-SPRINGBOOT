package com.diana.auditinsightbackendspringboot.Controllers;

import com.diana.auditinsightbackendspringboot.DTOs.EvidenceSignaturesResponse;
import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.RequestSignatureRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignEvidenceRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureRequestResponse;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureResponse;
import com.diana.auditinsightbackendspringboot.Services.SignatureService;
import com.diana.auditinsightbackendspringboot.Services.SignedVersionService;
import com.diana.auditinsightbackendspringboot.Services.SigningModeService;
import com.diana.auditinsightbackendspringboot.Services.SigningVerificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api")
@Tag(name = "Signatures", description = "Optional e-signatures on evidence documents")
@SecurityRequirement(name = "bearerAuth")
public class SignatureController {

    static final String HEADER_VERSION = "X-Document-Version";
    static final String HEADER_SHA256 = "X-Document-SHA256";

    private final SignatureService signatureService;
    private final SignedVersionService signedVersionService;
    private final SigningModeService signingMode;

    public SignatureController(SignatureService signatureService, SignedVersionService signedVersionService,
                               SigningModeService signingMode) {
        this.signatureService = signatureService;
        this.signedVersionService = signedVersionService;
        this.signingMode = signingMode;
    }

    @PostMapping("/evidence/{evidenceId}/signatures")
    @Operation(summary = "Sign a document",
            description = "Signs the evidence document as the logged-in user. Optional: nobody has to ask you first. " +
                    "Requires verificationCode: a fresh code emailed to the signer for this document via " +
                    "POST /evidence/{evidenceId}/signatures/verification-code. The signer's name and the time are recorded by the server. Any active member of the " +
                    "organisation (including auditors) can sign; each person can sign a document once. " +
                    "If someone had requested your signature, that request is marked SIGNED.")
    public Mono<ResponseEntity<SignatureResponse>> sign(
            Authentication auth,
            @PathVariable UUID evidenceId,
            @Valid @RequestBody(required = false) SignEvidenceRequest body,
            ServerHttpRequest request) {
        return signatureService.sign(auth.getName(), evidenceId, body == null ? new SignEvidenceRequest() : body,
                        RequestMeta.from(request))
                .map(r -> new ResponseEntity<>(r, HttpStatus.CREATED));
    }

    @PostMapping("/evidence/{evidenceId}/signatures/verification-code")
    @Operation(summary = "Email me a code to sign this document",
            description = "Re-verifies the signer's email before signing: sends a 6-digit code to the logged-in " +
                    "user's email. The code is needed to sign this document once and expires after 10 minutes. " +
                    "A new code can be requested after 60 seconds; requesting one makes the previous code invalid.")
    public Mono<ResponseEntity<SigningVerificationService.CodeSent>> requestVerificationCode(
            Authentication auth,
            @PathVariable UUID evidenceId) {
        return signatureService.requestVerificationCode(auth.getName(), evidenceId).map(ResponseEntity::ok);
    }

    @GetMapping("/evidence/{evidenceId}/signatures")
    @Operation(summary = "List signatures on a document",
            description = "Returns who signed (name and time) plus any signature requests still pending. All members.")
    public Mono<ResponseEntity<EvidenceSignaturesResponse>> list(
            Authentication auth,
            @PathVariable UUID evidenceId) {
        return signatureService.list(auth.getName(), evidenceId).map(ResponseEntity::ok);
    }

    @PostMapping("/evidence/{evidenceId}/signature-requests")
    @Operation(summary = "Ask members or outside people to sign a document",
            description = "Creates a pending signature request for each selected active member of the organisation. " +
                    "Requests are optional nudges; those members (and anyone else) can still sign without one. " +
                    "People outside the organisation go in guests: each gets a private signing link by email that " +
                    "works for 14 days and needs no account.")
    public Mono<ResponseEntity<List<SignatureRequestResponse>>> request(
            Authentication auth,
            @PathVariable UUID evidenceId,
            @Valid @RequestBody RequestSignatureRequest body,
            ServerHttpRequest request) {
        return signatureService.requestSignatures(auth.getName(), evidenceId, body, RequestMeta.from(request))
                .map(r -> new ResponseEntity<>(r, HttpStatus.CREATED));
    }

    @GetMapping("/evidence/{evidenceId}/download-signed")
    @Operation(summary = "Download a document with its signatures",
            description = "Returns the document as a PDF with a signature page (signature, name, email and time of " +
                    "each signer) added after the original content. PDFs get the page appended, PNG/JPG images are " +
                    "wrapped into a PDF, and Word (DOCX) and Excel (XLS/XLSX) files, which cannot be stamped, return " +
                    "a separate signature certificate PDF (named *-signatures.pdf) instead of the document. " +
                    "The file is the stored signed version, so Preview and Download return identical bytes; the " +
                    "X-Document-Version and X-Document-SHA256 headers identify it. Fails if nobody has signed yet.")
    public Mono<ResponseEntity<byte[]>> downloadSigned(
            Authentication auth,
            @PathVariable UUID evidenceId,
            ServerHttpRequest request) {
        return signedVersionService.serve(auth.getName(), evidenceId, RequestMeta.from(request))
                .map(doc -> ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_PDF)
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                ContentDisposition.attachment().filename(doc.fileName()).build().toString())
                        .header(HEADER_VERSION, String.valueOf(doc.versionNo()))
                        .header(HEADER_SHA256, doc.sha256())
                        .eTag("\"" + doc.sha256() + "\"")
                        .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, String.join(", ",
                                HttpHeaders.CONTENT_DISPOSITION, HEADER_VERSION, HEADER_SHA256, HttpHeaders.ETAG))
                        .body(doc.bytes()));
    }

    @GetMapping("/evidence/{evidenceId}/signing-base")
    @Operation(summary = "Get the document to place a signature on",
            description = "Returns the exact PDF a signer should position their signature on: the current signed " +
                    "version, or the original (images are put on an A4 page) when nobody has signed yet. Signature " +
                    "positions are fractions of these pages as displayed. Send the X-Document-SHA256 header value " +
                    "back as baseSha256 when signing. PDF and image documents only.")
    public Mono<ResponseEntity<byte[]>> signingBase(
            Authentication auth,
            @PathVariable UUID evidenceId) {
        return signedVersionService.signingBase(auth.getName(), evidenceId)
                .map(doc -> ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_PDF)
                        .header(HEADER_VERSION, String.valueOf(doc.versionNo()))
                        .header(HEADER_SHA256, doc.sha256())
                        .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, String.join(", ", HEADER_VERSION, HEADER_SHA256))
                        .body(doc.bytes()));
    }

    @GetMapping("/signing/capabilities")
    @Operation(summary = "What can be signed on the page",
            description = "Tells the app, before upload, which file types are signed by placing the signature on the "
                    + "page. Word/Excel are included only when document conversion is configured; otherwise they are "
                    + "signed with a separate signature certificate.")
    public Mono<Map<String, Object>> signingCapabilities() {
        List<String> placeable = Stream.of("pdf", "png", "jpg", "jpeg", "docx", "xlsx", "xls")
                .filter(signingMode::placeableType).toList();
        return Mono.just(Map.of("placeableFileTypes", placeable,
                "officeConversion", signingMode.placeableType("docx")));
    }

    @GetMapping("/signature-requests/pending")
    @Operation(summary = "My pending signature requests",
            description = "Signature requests addressed to the logged-in user that are still waiting.")
    public Flux<SignatureRequestResponse> pending(Authentication auth) {
        return signatureService.pendingForMe(auth.getName());
    }

    @PostMapping("/signature-requests/{requestId}/decline")
    @Operation(summary = "Decline a signature request",
            description = "Declines a request addressed to you. You can still sign the document later if you change your mind.")
    public Mono<ResponseEntity<SignatureRequestResponse>> decline(
            Authentication auth,
            @PathVariable UUID requestId,
            ServerHttpRequest request) {
        return signatureService.decline(auth.getName(), requestId, RequestMeta.from(request)).map(ResponseEntity::ok);
    }

    @PostMapping("/signature-requests/{requestId}/cancel")
    @Operation(summary = "Cancel a signature request",
            description = "Withdraws a pending request, for example a guest link sent to the wrong address. The member "
                    + "who sent it or the organisation owner can cancel; a guest's link stops working immediately.")
    public Mono<ResponseEntity<SignatureRequestResponse>> cancel(
            Authentication auth,
            @PathVariable UUID requestId,
            ServerHttpRequest request) {
        return signatureService.cancel(auth.getName(), requestId, RequestMeta.from(request)).map(ResponseEntity::ok);
    }
}
