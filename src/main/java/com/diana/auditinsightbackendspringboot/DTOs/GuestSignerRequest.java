package com.diana.auditinsightbackendspringboot.DTOs;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/** Someone outside the organisation who is asked to sign through an emailed link (no account needed). */
@Getter
@Setter
public class GuestSignerRequest {
    @NotBlank(message = "enter the guest's email address")
    @Email(message = "provide valid emails")
    @Size(max = 255)
    private String email;

    /** Optional: how to greet them in the email. Defaults to the email address. */
    @Size(max = 255, message = "name is too long")
    private String name;
}
