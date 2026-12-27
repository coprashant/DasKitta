package com.meroshare.backend.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;
import java.util.List;

@Data
public class IpoApplyRequest {

    @NotBlank(message = "Share ID is required")
    private String shareId;

    @NotBlank(message = "Company name is required")
    private String companyName;

    // the real per issue minimum is enforced in IpoService from MeroShare's minUnit
    @Min(value = 1, message = "Kitta must be at least 1")
    private int kitta;

    @NotEmpty(message = "Select at least one account")
    private List<Long> accountIds;
}