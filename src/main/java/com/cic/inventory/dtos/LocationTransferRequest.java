package com.cic.inventory.dtos;

import lombok.Data;

import java.time.LocalDate;

@Data
public class LocationTransferRequest {
    private Long assetId;
    private String transferType;     // "location" or "both"
    private LocalDate transferDate;
    private String reason;
    private Long toLocationId;
    private Long toEmployeeId;       // may be null
    private String newAssetCode;     // typed by the user
}
