package com.diana.auditinsightbackendspringboot.Controllers;

import com.diana.auditinsightbackendspringboot.DTOs.GuestSigningView;
import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.SignEvidenceRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureResponse;
import com.diana.auditinsightbackendspringboot.Services.GuestSigningService;
import com.diana.auditinsightbackendspringboot.Services.SignedVersionService;
import com.diana.auditinsightbackendspringboot.Services.SigningVerificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

/**
 * Public endpoints for people outside the organisation who were sent a signing link. No login: the secret token in
 * the link is the credential, and signing also needs a one-time code emailed to the guest.
 */
@RestController
@RequestMapping("/api/public/guest-signing/{token}")
@Tag(name = "Guest signing", description = "Signing links for people outside the organisation (no account)")
public class GuestSigningController {

    private final GuestSigningService guestSigningService;

    public GuestSigningController(GuestSigningService guestSigningService) {
        this.guestSigningService = guestSigningService;
    }

    @GetMapping
    @Operation(summary = "Open a signing link",
            description = "The document, who asked, their message, and the link's state: PENDING (can sign), SIGNED, "
                    + "DECLINED, CANCELLED, EXPIRED or UNAVAILABLE.")
    public Mono<ResponseEntity<GuestSigningView>> view(@PathVariable String token, ServerHttpRequest request) {
        return guestSigningService.view(token, RequestMeta.from(request))
                .map(v -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(v));
    }

    @GetMapping("/document")
    @Operation(summary = "The document to sign",
            description = "The exact PDF to place the signature on. Send the X-Document-SHA256 header back as "
                    + "baseSha256 when signing. Pending requests only.")
    public Mono<ResponseEntity<byte[]>> document(@PathVariable String token) {
        return guestSigningService.signingDocument(token).map(doc -> pdf(doc, false));
    }

    @PostMapping("/verification-code")
    @Operation(summary = "Email me a code to sign",
            description = "Sends a 6-digit code to the email address the link was sent to. It expires after 10 minutes; "
                    + "a new one can be requested after 60 seconds.")
    public Mono<ResponseEntity<SigningVerificationService.CodeSent>> sendCode(@PathVariable String token) {
        return guestSigningService.sendCode(token).map(ResponseEntity::ok);
    }

    @PostMapping("/sign")
    @Operation(summary = "Sign the document",
            description = "Signs as the guest. Requires verificationCode from POST verification-code, and a drawn or "
                    + "typed signature; placements are optional (without them the signature goes in the signature block).")
    public Mono<ResponseEntity<SignatureResponse>> sign(@PathVariable String token,
                                                        @Valid @RequestBody SignEvidenceRequest body,
                                                        ServerHttpRequest request) {
        return guestSigningService.sign(token, body, RequestMeta.from(request))
                .map(r -> new ResponseEntity<>(r, HttpStatus.CREATED));
    }

    @PostMapping("/decline")
    @Operation(summary = "Decline to sign")
    public Mono<ResponseEntity<GuestSigningView>> decline(@PathVariable String token, ServerHttpRequest request) {
        return guestSigningService.decline(token, RequestMeta.from(request)).map(ResponseEntity::ok);
    }

    @GetMapping("/signed-copy")
    @Operation(summary = "Download the signed copy", description = "Available once the guest has signed.")
    public Mono<ResponseEntity<byte[]>> signedCopy(@PathVariable String token, ServerHttpRequest request) {
        return guestSigningService.signedCopy(token, RequestMeta.from(request)).map(doc -> pdf(doc, true));
    }

    private static ResponseEntity<byte[]> pdf(SignedVersionService.ServedVersion doc, boolean attachment) {
        ResponseEntity.BodyBuilder b = ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(SignatureController.HEADER_VERSION, String.valueOf(doc.versionNo()))
                .header(SignatureController.HEADER_SHA256, doc.sha256())
                .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, String.join(", ", HttpHeaders.CONTENT_DISPOSITION,
                        SignatureController.HEADER_VERSION, SignatureController.HEADER_SHA256));
        if (attachment) {
            b.header(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment().filename(doc.fileName()).build().toString());
        }
        return b.body(doc.bytes());
    }
}
