package com.bank.vam.ai.extraction;

import com.bank.vam.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** "Start from an invoice" on Create Payable. Reads only; the payable is created by the form as before. */
@RestController
@RequestMapping("/api/v1/payables/extract")
@RequiredArgsConstructor
public class InvoiceExtractionController {

    private final InvoiceExtractionService extraction;

    @GetMapping("/available")
    public ApiResponse<Map<String, Boolean>> available() {
        return ApiResponse.success(Map.of("available", extraction.available()));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<InvoiceExtractionService.Extraction>> extract(
            @RequestParam("file") MultipartFile file, @RequestParam UUID corporateId) throws IOException {
        return ResponseEntity.ok(ApiResponse.success(
                extraction.extract(corporateId, file.getOriginalFilename(), file.getBytes())));
    }
}
