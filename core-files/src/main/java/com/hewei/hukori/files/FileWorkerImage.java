package com.hewei.hukori.files;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Immutable image belonging to one installed module generation; never follows an updated APK. */
public final class FileWorkerImage {
    public static final int MAX_BYTES = 8 * 1024 * 1024;
    private final byte[] bytes;
    public final String abi;
    public final String sha256;

    private FileWorkerImage(byte[] bytes, String abi) {
        this.bytes = bytes;
        this.abi = abi;
        this.sha256 = hex(digest().digest(bytes));
    }

    public static FileWorkerImage capture(File apk, String[] supportedAbis) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = null;
            String abi = null;
            for (String candidate : supportedAbis) {
                if (machine(candidate) == 0) continue;
                ZipEntry found = zip.getEntry("assets/hukori-files/" + candidate + "/worker");
                if (found != null) { entry = found; abi = candidate; break; }
            }
            if (entry == null) throw new IOException("Native file worker missing for the supported process ABIs");
            if (entry.getSize() < 52 || entry.getSize() > MAX_BYTES || entry.getCrc() < 0)
                throw new IOException("Invalid native file image size or CRC");
            byte[] image = new byte[(int) entry.getSize()];
            CRC32 crc = new CRC32();
            try (InputStream input = zip.getInputStream(entry)) {
                int at = 0;
                while (at < image.length) {
                    int count = input.read(image, at, image.length - at);
                    if (count < 0) throw new EOFException("Short native file image");
                    if (count == 0) throw new IOException("Native file image read made no progress");
                    crc.update(image, at, count); at += count;
                }
                if (input.read() != -1) throw new IOException("Native file image exceeds its declared size");
            }
            if (crc.getValue() != entry.getCrc()) throw new IOException("Native file image CRC mismatch");
            int elfClass = abi.equals("arm64-v8a") || abi.equals("x86_64") ? 2 : 1;
            int elfMachine = (image[18] & 255) | ((image[19] & 255) << 8);
            int headerSize = elfClass == 2 ? 64 : 52;
            int sizeOffset = elfClass == 2 ? 52 : 40;
            int declaredHeader = image.length < headerSize ? 0 : (image[sizeOffset] & 255) | ((image[sizeOffset+1] & 255) << 8);
            int type = (image[16] & 255) | ((image[17] & 255) << 8);
            if (image.length < headerSize || declaredHeader != headerSize || (type != 2 && type != 3)
                    || image[0] != 0x7f || image[1] != 'E' || image[2] != 'L' || image[3] != 'F'
                    || image[4] != elfClass || image[5] != 1 || image[6] != 1 || elfMachine != machine(abi))
                throw new IOException("Native file image ELF/ABI mismatch: " + abi);
            return new FileWorkerImage(image, abi);
        }
    }

    public int size() { return bytes.length; }

    /** The caller owns the unique file and its mode; this method never touches the source APK. */
    public void write(File target) throws IOException {
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(bytes); output.getFD().sync();
        }
        MessageDigest hash = digest();
        int total = 0;
        try (InputStream input = new FileInputStream(target)) {
            byte[] buffer = new byte[65536]; int n;
            while ((n = input.read(buffer)) != -1) {
                total += n;
                if (total > bytes.length) throw new IOException("Native file bootstrap grew during verification");
                hash.update(buffer, 0, n);
            }
        }
        if (total != bytes.length || !hex(hash.digest()).equals(sha256))
            throw new IOException("Native file bootstrap integrity mismatch");
    }

    private static int machine(String abi) {
        switch (abi) {
            case "arm64-v8a": return 183;
            case "armeabi-v7a": return 40;
            case "x86": return 3;
            case "x86_64": return 62;
            default: return 0;
        }
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static String hex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2]; String digits = "0123456789abcdef";
        for (int i = 0; i < bytes.length; i++) {
            chars[i * 2] = digits.charAt((bytes[i] >>> 4) & 15); chars[i * 2 + 1] = digits.charAt(bytes[i] & 15);
        }
        return new String(chars);
    }
}
