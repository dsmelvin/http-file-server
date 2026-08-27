package com.kumo.server.util;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class FileUtil {

    private final String uploadDir;

    /**
     * Optional hard cap for uploads in bytes. {@code 0} or less means no limit, which is the
     * default: uploads are then bounded only by the free disk space of the storage volume.
     */
    private final long maxUploadSizeBytes;

    private final Path storagePath;

    /**
     * Configuration is injected through the constructor: the {@code @Value} fields used to be read
     * inside the constructor body, which runs before field injection, so {@code file.upload-dir}
     * was silently ignored and storage always resolved to {@code ./storage}.
     */
    public FileUtil(@Value("${file.upload-dir:./storage}") String uploadDir,
                    @Value("${file.upload.max-size-bytes:0}") long maxUploadSizeBytes) throws IOException {
        this.uploadDir = (uploadDir == null || uploadDir.trim().isEmpty()) ? "./storage" : uploadDir;
        this.maxUploadSizeBytes = maxUploadSizeBytes;
        this.storagePath = Paths.get(this.uploadDir);
        Files.createDirectories(this.storagePath);
    }

    public String getStoragePath() {
        return uploadDir;
    }

    /**
     * Upload a file to storage from a multipart form part.
     *
     * <p>No size limit is enforced by default (see {@code file.upload.max-size-bytes}). The part is
     * handed to {@link MultipartFile#transferTo(File)} instead of being copied through the JVM, so
     * the servlet container can move the spooled part in place rather than reading and writing the
     * whole file again.
     */
    public File uploadFile(MultipartFile multipartFile, String filename) throws IOException {
        if (multipartFile == null || multipartFile.isEmpty()) {
            throw new IllegalArgumentException("Empty file");
        }

        if (!isValidFilename(filename)) {
            throw new IllegalArgumentException("Invalid file or filename");
        }

        checkSize(multipartFile.getSize());

        String originalFilename = multipartFile.getOriginalFilename() != null ?
                multipartFile.getOriginalFilename().replace('\\', '/') : filename;
        Path filePath = resolveTarget(originalFilename);

        // Absolute path: a relative one would be resolved against the container's multipart
        // temp directory instead of the storage directory.
        multipartFile.transferTo(filePath.toAbsolutePath().toFile());

        return filePath.toFile();
    }

    /**
     * Upload a file by streaming the raw request body to storage.
     *
     * <p>Suits multi-gigabyte uploads: the bytes are piped to disk in small buffers, nothing is
     * buffered in memory and no multipart temp file is created.
     */
    public File uploadFile(InputStream content, String filename) throws IOException {
        if (content == null) {
            throw new IllegalArgumentException("Empty file");
        }

        if (!isValidFilename(filename)) {
            throw new IllegalArgumentException("Invalid file or filename");
        }

        Path filePath = resolveTarget(filename);
        long written;
        try (InputStream in = content) {
            written = Files.copy(in, filePath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ex) {
            // An aborted or reset upload would otherwise leave a truncated file that is
            // indistinguishable from a complete one in /list and on /download.
            try {
                Files.deleteIfExists(filePath);
            } catch (IOException cleanupFailed) {
                ex.addSuppressed(cleanupFailed);
            }
            throw ex;
        }

        if (written == 0) {
            Files.deleteIfExists(filePath);
            throw new IllegalArgumentException("Empty file");
        }
        checkSize(written);

        return filePath.toFile();
    }

    /**
     * Builds a collision-free target path inside the storage directory, keeping the filename
     * readable by prefixing it with the upload timestamp.
     */
    private Path resolveTarget(String filename) throws IOException {
        String safeName = "upload_" + System.currentTimeMillis() + "_"
                + Paths.get(filename).getFileName().toString();
        Path filePath = storagePath.resolve(safeName).normalize();
        Files.createDirectories(filePath.getParent());
        return filePath;
    }

    private void checkSize(long size) {
        if (maxUploadSizeBytes > 0 && size > maxUploadSizeBytes) {
            throw new IllegalArgumentException("File too large: " + formatSize(size)
                    + " exceeds limit of " + formatSize(maxUploadSizeBytes));
        }
    }

    /**
     * Validate filename - check for path traversal and allowed extensions
     */
    public boolean isValidFilename(String filename) {
        if (filename == null || filename.trim().isEmpty()) {
            return false;
        }

        // Check for path traversal attempts
        String normalizedPath = Paths.get(filename).normalize().toString();
        if (normalizedPath.contains("..") || normalizedPath.startsWith("/")) {
            return false;
        }

        // Extract extension and verify it's allowed
        int lastDotIndex = filename.lastIndexOf('.');
        boolean hasExtension = lastDotIndex > 0 && lastDotIndex < filename.length() - 1;
        
        if (hasExtension) {
            String extension = filename.substring(lastDotIndex + 1).toLowerCase();
            if (!ALLOWED_EXTENSIONS_SET.contains(extension)) {
                return false;
            }
        } else {
            // Files without extensions are not allowed
            return false;
        }

        // Check for null bytes
        if (filename.indexOf('\u0000') >= 0) {
            return false;
        }

        // Check for reserved Windows filenames
        String[] reservedWindows = {"con", "prn", "aux", "nul"};
        for (String res : reservedWindows) {
            if (filename.toLowerCase().startsWith(res.toLowerCase())) {
                return false;
            }
        }

        return true;
    }

    /**
     * List all uploaded files with metadata
     */
    public List<FileEntry> listFiles() {
        List<FileEntry> fileEntries = new ArrayList<>();
        try (var stream = Files.walk(storagePath)) {
            stream.filter(Files::isRegularFile)
                  .forEach(path -> {
                      try {
                          fileEntries.add(createFileEntryFromPath(path));
                      } catch (IOException e) {
                          // Skip files we can't read
                      }
                  });
        } catch (IOException e) {
            // If walk fails, just return what we have
        }
        return fileEntries;
    }

    /**
     * Search files by name pattern
     */
    public List<FileEntry> searchFiles(String query) {
        if (query == null || query.trim().isEmpty()) {
            return listFiles();
        }

        String queryPattern = query.toLowerCase() + "*";
        try (var stream = Files.walk(storagePath)) {
            List<FileEntry> files = new ArrayList<>();
            stream.filter(Files::isRegularFile)
                  .forEach(path -> {
                      try {
                          FileEntry entry = createFileEntryFromPath(path);
                          if (entry.getFilename().toLowerCase().contains(query.toLowerCase())) {
                              files.add(entry);
                          }
                      } catch (IOException e) {
                          // Skip files we can't read
                      }
                  });
            return files;
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    /**
     * Delete a file by filename
     */
    public void deleteFile(String filename) throws IOException {
        Path filePath = storagePath.resolve(filename.replace('\\', '/'));
        if (Files.exists(filePath)) {
            Files.delete(filePath);
        }
    }

    private static FileEntry createFileEntryFromPath(Path file) throws IOException {
        long size = Files.size(file);
        String fileName = size > 0 ? Paths.get(file.toString()).getFileName().toString() : "";

        // Get the last modified time as a timestamp string
        java.io.File fileObj = file.toFile();
        long lastModified = fileObj.lastModified();
        String lastModifiedStr = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'").format(
                new Date(lastModified)
        );

        return new FileEntry(
                fileName,
                getMimeType(fileName),
                formatSize(size),
                lastModifiedStr,
                size
        );
    }

    private static String getMimeType(String filename) {
        String ext = "." + (filename != null ? filename.substring(filename.lastIndexOf('.') + 1) : "");
        switch (ext.toLowerCase()) {
            case ".txt": return "text/plain";
            case ".pdf": return "application/pdf";
            case ".png": return "image/png";
            case ".jpg", ".jpeg": return "image/jpeg";
            case ".gif": return "image/gif";
            case ".html": return "text/html";
            case ".css": return "text/css";
            case ".js": return "application/javascript";
            case ".json": return "application/json";
            case ".xml": return "application/xml";
            case ".csv": return "text/csv";
            case ".md": return "text/markdown";
            case ".zip": return "application/zip";
            default: return "application/octet-stream";
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        if (bytes < 1024L * 1024 * 1024 * 1024) return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        return String.format("%.2f TB", bytes / (1024.0 * 1024 * 1024 * 1024));
    }

    public static class FileEntry {
        private final String filename;
        private final String mimeType;
        private final String size;
        private final String lastModified;
        private final long sizeBytes;

        public FileEntry(String filename, String mimeType, String size, String lastModified, long sizeBytes) {
            this.filename = filename;
            this.mimeType = mimeType;
            this.size = size;
            this.lastModified = lastModified;
            this.sizeBytes = sizeBytes;
        }

        public String getFilename() { return filename; }
        public String getMimeType() { return mimeType; }
        public String getSize() { return size; }
        public String getLastModified() { return lastModified; }
        public long getSizeBytes() { return sizeBytes; }

        @Override
        public String toString() {
            return filename;
        }
    }

    public static class FileDownloadResponse {
        private final String filename;
        private final String contentType;
        private final long contentLength;
        private final boolean success;
        private final String message;

        public FileDownloadResponse(String filename, String contentType, long contentLength, boolean success, String message) {
            this.filename = filename;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.success = success;
            this.message = message;
        }

        public String getFilename() { return filename; }
        public String getContentType() { return contentType; }
        public long getContentLength() { return contentLength; }
        public boolean isSuccess() { return success; }
        public String getMessage() { return message; }
    }

    /**
     * Upload allowlist. Besides the document/image formats, this includes the container, archive,
     * database and media formats large files usually arrive in (.iso, .tar.gz, .mp4, ...), since
     * those are the ones multi-gigabyte uploads carry. Downloads always use
     * {@code Content-Disposition: attachment}, so these are never rendered inline.
     */
    private static final Set<String> ALLOWED_EXTENSIONS_SET = new HashSet<>(Arrays.asList(
            "txt", "pdf", "png", "jpg", "jpeg", "gif", "html", "css", "js", "json",
            "xml", "csv", "md", "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz",
            "iso", "bin", "img", "dmg", "vmd", "qcow2",
            "mp4", "mkv", "mov", "avi", "webm",
            "sqlite", "db", "sql", "parquet", "log"
    ));
}
