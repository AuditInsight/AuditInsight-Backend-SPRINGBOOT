package com.diana.auditinsightbackendspringboot.DTOs;

import java.time.LocalDateTime;

/**
 * What a guest sees when they open their signing link: the document, who asked, and whether they can still sign.
 *
 * @param state       PENDING (can sign), SIGNED, DECLINED, CANCELLED, EXPIRED, or UNAVAILABLE (the organisation has
 *                    no active plan right now)
 * @param placeable   true when the signature is placed on the document's pages; false when signing adds a signature
 *                    certificate instead (some Word/Excel files)
 */
public record GuestSigningView(
        String documentName,
        String fileType,
        String organisationName,
        String requestedByName,
        String message,
        String guestEmail,
        String guestName,
        String state,
        LocalDateTime expiresAt,
        LocalDateTime respondedAt,
        boolean placeable) {
}
