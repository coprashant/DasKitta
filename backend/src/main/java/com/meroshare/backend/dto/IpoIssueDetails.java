package com.meroshare.backend.dto;

import lombok.Builder;
import lombok.Data;

// per issue limits and price from GET /active/{companyShareId}, null when MeroShare omits a field
@Data
@Builder
public class IpoIssueDetails {
    private String companyShareId;
    private Integer minUnit;
    private Integer maxUnit;
    private Double sharePerUnit;
    private Double shareValue;
    private String shareTypeName;
    private String shareGroupName;
}
