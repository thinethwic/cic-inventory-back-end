package com.cic.inventory.services.impl;

import com.cic.inventory.dtos.AssetDTO;
import com.cic.inventory.dtos.responses.AssetBreakdownDTO;
import com.cic.inventory.dtos.responses.AssetResponseDTO;
import com.cic.inventory.dtos.responses.DashboardStatsDTO;
import com.cic.inventory.dtos.responses.WarrantyExpiringDTO;
import com.cic.inventory.entities.*;
import com.cic.inventory.entities.types.AssetStatus;
import com.cic.inventory.exceptions.InventoryException;
import com.cic.inventory.repositories.AssetRepositories;
import com.cic.inventory.repositories.EmployeeRepositories;
import com.cic.inventory.repositories.LocationRepositories;
import com.cic.inventory.repositories.SupplierRepositories;
import com.cic.inventory.repositories.specifications.AssetSpecifications;
import com.cic.inventory.services.AssetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class AssetServiceImpl implements AssetService {

    private final AssetRepositories assetRepositories;
    private final ModelMapper modelMapper;
    private final EmployeeRepositories employeeRepositories;
    private final LocationRepositories locationRepositories;
    private final SupplierRepositories supplierRepositories;

    @Override
    @CacheEvict(value = "assets", allEntries = true)
    public Asset createNewAsset(AssetDTO assetDTO) {
        try {
            Location location = locationRepositories.findById(assetDTO.getLocationId())
                    .orElseThrow(() -> new InventoryException("Location not found", HttpStatus.NOT_FOUND));

            Supplier supplier = supplierRepositories.findById(assetDTO.getSupplierId())
                    .orElseThrow(() -> new InventoryException("Supplier not found", HttpStatus.NOT_FOUND));

            Employee employee = null;
            if (assetDTO.getAssignedToId() != null) {
                employee = employeeRepositories.findById(assetDTO.getAssignedToId())
                        .orElseThrow(() -> new InventoryException("Employee not found", HttpStatus.NOT_FOUND));
            }

            String serial = normalizeSerial(assetDTO.getSerialNo());
            assetDTO.setSerialNo(serial);
            if (serial != null && assetRepositories.existsBySerialNoAndStatusNot(serial, AssetStatus.TRANSFERRED)) {
                throw new InventoryException("Serial number already exists", HttpStatus.CONFLICT);
            }

            Asset asset = modelMapper.map(assetDTO, Asset.class);
            asset.setLocation(location);
            asset.setAssignedTo(employee);
            asset.setSupplier(supplier);
            asset.setAssetValue(assetDTO.getAssetValue());

            return assetRepositories.save(asset);

        } catch (DataIntegrityViolationException e) {
            log.error("Data integrity violation while creating asset: {}", e.getMessage());
            throw new InventoryException("Asset with this serial number or asset code already exists", HttpStatus.CONFLICT);
        } catch (InventoryException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to create new asset", e);
            throw new InventoryException("Failed to create new asset", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    @Cacheable(value = "assets", key = "'all_' + #pageable.pageNumber + '_' + #pageable.pageSize + '_' + #search + '_' + #status + '_' + #category + '_' + #location + '_' + #supplier")
    public Page<AssetResponseDTO> getAllAsset(
            Pageable pageable,
            String search,
            String status,
            String category,
            String location,
            String supplier
    ) {
        try {
            Specification<Asset> spec = AssetSpecifications.build(location, null, search, status, category, supplier);
            return assetRepositories.findAll(spec, pageable).map(this::toResponse);
        } catch (InvalidDataAccessResourceUsageException e) {
            log.error("Database schema mismatch while fetching assets: {}", e.getMostSpecificCause().getMessage());
            throw new InventoryException("Service unavailable due to a configuration issue. Please contact support.", HttpStatus.INTERNAL_SERVER_ERROR);
        } catch (Exception e) {
            log.error("Failed to get all assets", e);
            throw new InventoryException("Failed to get all assets", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    public Page<AssetResponseDTO> getAssetsByLocation(String locationName, Pageable pageable) {
        try {
            return assetRepositories
                    .findByLocation_NameIgnoreCase(locationName, pageable)
                    .map(this::toResponse);
        } catch (Exception e) {
            log.error("Failed to get assets for location: {}", locationName, e);
            throw new InventoryException("Failed to get assets", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    public Page<AssetResponseDTO> getAssetsByDepartment(String departmentName, Pageable pageable) {
        try {
            return assetRepositories
                    .findByAssignedTo_Department_NameIgnoreCase(departmentName, pageable)
                    .map(this::toResponse);
        } catch (Exception e) {
            log.error("Failed to get assets for department: {}", departmentName, e);
            throw new InventoryException("Failed to get assets", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    @Cacheable(value = "assets", key = "'scope_' + #locationName + '_' + #departmentName + '_' + #pageable.pageNumber + '_' + #pageable.pageSize + '_' + #search + '_' + #status + '_' + #category + '_' + #supplier")
    public Page<AssetResponseDTO> getAssetsByAccessScope(
            String locationName,
            String departmentName,
            Pageable pageable,
            String search,
            String status,
            String category,
            String supplier
    ) {
        try {
            if (locationName == null || locationName.isBlank()) {
                return Page.empty(pageable);
            }

            Specification<Asset> spec = AssetSpecifications.build(locationName, departmentName, search, status, category, supplier);
            return assetRepositories.findAll(spec, pageable).map(this::toResponse);

        } catch (InventoryException exception) {
            throw exception;
        } catch (Exception exception) {
            log.error("Failed to get assets for access scope", exception);
            throw new InventoryException("Failed to get assets", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Override
    @Cacheable(value = "assets", key = "'stats_' + #locationName + '_' + #departmentName")
    public DashboardStatsDTO getDashboardStats(String locationName, String departmentName) {
        long total = assetRepositories.count(AssetSpecifications.build(locationName, departmentName, null, null, null, null))
                - assetRepositories.count(AssetSpecifications.build(locationName, departmentName, null, "TRANSFERRED", null, null));
        long assigned = assetRepositories.count(AssetSpecifications.build(locationName, departmentName, null, "ASSIGNED", null, null));
        long inRepair = assetRepositories.count(AssetSpecifications.build(locationName, departmentName, null, "MAINTENANCE", null, null));
        long disposed = assetRepositories.count(AssetSpecifications.build(locationName, departmentName, null, "RETIRED", null, null));

        LocalDate today = LocalDate.now();
        LocalDate cutoff = today.plusDays(60);
        String lowerLocation = locationName != null && !locationName.isBlank() ? locationName.toLowerCase(Locale.ROOT) : null;
        String lowerDepartment = departmentName != null && !departmentName.isBlank() ? departmentName.toLowerCase(Locale.ROOT) : null;
        List<WarrantyExpiringDTO> warrantyExpiring = assetRepositories
                .findWarrantyExpiring(lowerLocation, lowerDepartment, today, cutoff, PageRequest.of(0, 5))
                .stream()
                .map(a -> new WarrantyExpiringDTO(a.getAssetCode(), a.getBrand(), a.getModel(), a.getWarrantyEnd()))
                .toList();

        return new DashboardStatsDTO(total, assigned, inRepair, disposed, warrantyExpiring);
    }

    @Override
    @Cacheable(value = "assets", key = "'breakdown'")
    public AssetBreakdownDTO getAssetBreakdown() {
        Map<String, Long> statusCounts = new LinkedHashMap<>();
        for (Object[] row : assetRepositories.countByStatusGroup()) {
            statusCounts.put(String.valueOf(row[0]), (Long) row[1]);
        }

        Map<String, Long> categoryCounts = new LinkedHashMap<>();
        for (Object[] row : assetRepositories.countByCategoryGroup()) {
            categoryCounts.put(String.valueOf(row[0]), (Long) row[1]);
        }

        return new AssetBreakdownDTO(statusCounts, categoryCounts);
    }

    @Override
    public AssetResponseDTO getAssetById(Long id) {
        try {
            Asset asset = assetRepositories.findById(id)
                    .orElseThrow(() -> new InventoryException("Asset Not Found", HttpStatus.NOT_FOUND));
            log.info("Successfully fetched asset {}", id);
            return toResponse(asset);
        } catch (InventoryException e) {
            log.warn("Asset not found with id: {}", id, e);
            throw e;
        }
    }

    @Override
    @CacheEvict(value = "assets", allEntries = true)
    public Asset updateAssetById(Long id, AssetDTO assetUpdateDTO) {
        try {
            Asset existing = assetRepositories.findById(id)
                    .orElseThrow(() -> new InventoryException("Asset not found", HttpStatus.NOT_FOUND));

            Employee employee = null;
            if (assetUpdateDTO.getAssignedToId() != null) {
                employee = employeeRepositories.findById(assetUpdateDTO.getAssignedToId())
                        .orElseThrow(() -> new InventoryException("Employee not found", HttpStatus.NOT_FOUND));
            }

            Location location = locationRepositories.findById(assetUpdateDTO.getLocationId())
                    .orElseThrow(() -> new InventoryException("Location not found", HttpStatus.NOT_FOUND));

            Supplier supplier = supplierRepositories.findById(assetUpdateDTO.getSupplierId())
                    .orElseThrow(() -> new InventoryException("Supplier not found", HttpStatus.NOT_FOUND));

            if (existing.getStatus() == AssetStatus.TRANSFERRED) {
                throw new InventoryException("Transferred assets cannot be edited", HttpStatus.BAD_REQUEST);
            }
            String serial = normalizeSerial(assetUpdateDTO.getSerialNo());
            assetUpdateDTO.setSerialNo(serial);
            if (serial != null && assetRepositories.existsBySerialNoAndStatusNotAndIdNot(
                    serial, AssetStatus.TRANSFERRED, id)) {
                throw new InventoryException("Serial number already exists", HttpStatus.CONFLICT);
            }

            modelMapper.map(assetUpdateDTO, existing);

            existing.setLocation(location);
            existing.setAssignedTo(employee);
            existing.setSupplier(supplier);
            existing.setAssetValue(assetUpdateDTO.getAssetValue());

            return assetRepositories.save(existing);

        } catch (InventoryException e) {
            throw e;
        } catch (DataIntegrityViolationException e) {
            log.error("Data integrity violation while updating asset: {}", e.getMessage());
            throw new InventoryException("Asset code or serial number already exists", HttpStatus.CONFLICT);
        } catch (Exception e) {
            log.error("Error updating asset", e);
            throw new InventoryException("Failed to update asset", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }
    @Override
    @CacheEvict(value = "assets", allEntries = true)
    public void deleteAsset(Long id) {
        try {
            assetRepositories.deleteById(id);
        } catch (DataIntegrityViolationException dataIntegrityViolationException){
            throw new InventoryException( "Failed to delete asset! This asset is linked to other records.",
                    HttpStatus.CONFLICT);
        } catch (Exception exception) {
            log.error("Failed to delete asset with id {}", id, exception);
            throw new InventoryException("Failed to delete asset", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }
    public Asset findByScan(String code) {
        String trimmed = code.trim();

        // Search by barcode first, then serial number, then asset code
        return assetRepositories.findByBarcode(trimmed)
                .or(() -> assetRepositories.findBySerialNo(trimmed))
                .or(() -> assetRepositories.findByAssetCode(trimmed))
                .or(() -> assetRepositories.findBySerialNoAndStatusNot(trimmed, AssetStatus.TRANSFERRED))
                .orElseThrow(() -> new InventoryException(
                        "Asset not found for scan code: " , HttpStatus.NOT_FOUND));
    }

    // ── Mapping helper ────────────────────────────────────────────────────────

    private AssetResponseDTO toResponse(Asset asset) {
        AssetResponseDTO dto = new AssetResponseDTO();
        dto.setId(asset.getId());
        dto.setAssetCode(asset.getAssetCode());
        dto.setBarcode(asset.getBarcode());
        dto.setCategory(asset.getCategory());
        dto.setBrand(asset.getBrand());
        dto.setModel(asset.getModel());
        dto.setSerialNo(asset.getSerialNo());
        dto.setStatus(asset.getStatus());
        dto.setPurchaseDate(asset.getPurchaseDate());
        dto.setWarrantyEnd(asset.getWarrantyEnd());
        dto.setQrCode(asset.getQrCode());
        dto.setCreatedAt(asset.getCreatedAt());
        dto.setUpdatedAt(asset.getUpdatedAt());
        dto.setAssetValue(asset.getAssetValue());

        // Location — name string + ID
        if (asset.getLocation() != null) {
            dto.setLocation(asset.getLocation().getName());
            dto.setLocationId(asset.getLocation().getId());   // ← ADD THIS
        }

        // Employee — "empId - name" string + ID
        if (asset.getAssignedTo() != null) {
            Employee emp = asset.getAssignedTo();
            dto.setAssignedTo(emp.getEmpId() + " - " + emp.getName());
            dto.setAssignedToId(emp.getId());                 // ← ADD THIS
        }

        // Supplier
        if (asset.getSupplier() != null) {
            dto.setSupplierId(asset.getSupplier().getId());
            dto.setSupplierName(asset.getSupplier().getName());
        }

        return dto;
    }

    private String normalizeSerial(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

}
