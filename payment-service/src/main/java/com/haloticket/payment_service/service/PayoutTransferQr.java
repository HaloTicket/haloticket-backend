package com.haloticket.payment_service.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.qrcode.QRCodeWriter;
import com.haloticket.payment_service.entity.Payout;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Locale;

public record PayoutTransferQr(String png, String memo, long amount) {
    public static PayoutTransferQr generate(Payout payout, long amount) {
        Integer bin = CassoVerification.bankBin(payout.getBankNameSnapshot());
        String number = payout.getAccountNumberSnapshot();
        if (bin == null || number == null || !number.matches("[0-9]{6,19}") || amount <= 0 || amount > 9_999_999_999_999L)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid VietQR transfer details");

        String code = payout.getId().replace("-", "").toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9]+")) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        String memo = "HALO " + code.substring(0, Math.min(20, code.length()));
        String recipient = field("00", bin.toString()) + field("01", number);
        String transfer = field("00", "A000000727") + field("01", recipient) + field("02", "QRIBFTTA");
        String payload = "000201010212" + field("38", transfer) + "5303704" + field("54", Long.toString(amount))
                + "5802VN" + field("62", field("08", memo)) + "6304";
        try {
            var matrix = new QRCodeWriter().encode(payload + checksum(payload), BarcodeFormat.QR_CODE, 360, 360);
            var bytes = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(matrix, "PNG", bytes);
            return new PayoutTransferQr(Base64.getEncoder().encodeToString(bytes.toByteArray()), memo, amount);
        } catch (WriterException | IOException ex) {
            throw new IllegalStateException("Cannot render VietQR", ex);
        }
    }

    private static String field(String tag, String value) {
        return tag + String.format(Locale.ROOT, "%02d", value.length()) + value;
    }

    // EMVCo CRC-16/CCITT-FALSE, including the checksum tag and length.
    private static String checksum(String payload) {
        int crc = 0xffff;
        for (char value : payload.toCharArray()) {
            crc ^= value << 8;
            for (int bit = 0; bit < 8; bit++)
                crc = ((crc << 1) ^ ((crc & 0x8000) == 0 ? 0 : 0x1021)) & 0xffff;
        }
        return String.format(Locale.ROOT, "%04X", crc);
    }
}
