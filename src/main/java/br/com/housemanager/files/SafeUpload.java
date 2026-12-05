package br.com.housemanager.files;

import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

public record SafeUpload(String mime, byte[] bytes) {
    public static SafeUpload read(MultipartFile file, boolean allowPdf) {
        if (file.isEmpty() || file.getSize() > 5 * 1024 * 1024) throw invalid();
        try {
            byte[] bytes = file.getBytes();
            if (prefix(bytes, 0xff, 0xd8, 0xff)) return new SafeUpload("image/jpeg", bytes);
            if (prefix(bytes, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) return new SafeUpload("image/png", bytes);
            if (allowPdf && prefix(bytes, '%', 'P', 'D', 'F', '-')) return new SafeUpload("application/pdf", bytes);
        } catch (IOException failure) {
            throw invalid();
        }
        throw invalid();
    }

    private static boolean prefix(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) {
            if (Byte.toUnsignedInt(bytes[index]) != prefix[index]) return false;
        }
        return true;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe um arquivo de formato permitido com até 5 MB.");
    }
}
