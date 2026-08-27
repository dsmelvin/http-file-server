package com.kumo.server.controller;

import com.kumo.server.util.FileUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileRestController {

    /** Range unit advertised in {@code Accept-Ranges} and expected in {@code Range} headers. */
    private static final String BYTES_UNIT = "bytes";

    /** Prefix every {@code Range} header handled by this server must start with. */
    private static final String BYTES_RANGE_PREFIX = BYTES_UNIT + "=";

    private final FileUtil fileUtil;

    /**
     * Upload a file
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<FileUtil.FileDownloadResponse> upload(@RequestParam("file") MultipartFile file,
                                                                 @RequestParam(value = "name", required = false, defaultValue = "")
                                                                 String filename) {
        try {
            var uploadedFile = fileUtil.uploadFile(file, filename);

            FileUtil.FileEntry entry = new FileUtil.FileEntry(
                    uploadedFile.getName(),
                    getMimeType(uploadedFile.getName()),
                    formatSize(uploadedFile.length()),
                    "", // lastModified will be populated later if needed
                    uploadedFile.length()
            );

            return ResponseEntity.ok(new FileUtil.FileDownloadResponse(
                    entry.getFilename(),
                    entry.getMimeType(),
                    entry.getSizeBytes(),
                    true,
                    "File uploaded successfully"
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new FileUtil.FileDownloadResponse(
                    "", "", 0, false, e.getMessage()
            ));
        } catch (IOException e) {
            return ResponseEntity.status(500).body(new FileUtil.FileDownloadResponse(
                    "", "", 0, false, "Failed to upload file: " + e.getMessage()
            ));
        }
    }

    /**
     * Upload a file by streaming the raw request body, as an alternative to {@code multipart/form-data}
     * for large uploads.
     *
     * <p>The body is piped straight to disk in small buffers: nothing is parsed into memory, no
     * multipart temp file is written, and no request size limit applies beyond the free space on the
     * storage volume.
     *
     * <pre>curl -T big.iso http://localhost:8080/api/files/upload/big.iso</pre>
     */
    @PutMapping("/upload/{filename}")
    public ResponseEntity<FileUtil.FileDownloadResponse> uploadByName(@PathVariable String filename,
                                                                      HttpServletRequest request) {
        try {
            var uploadedFile = fileUtil.uploadFile(request.getInputStream(), filename);

            return ResponseEntity.ok(new FileUtil.FileDownloadResponse(
                    uploadedFile.getName(),
                    getMimeType(uploadedFile.getName()),
                    uploadedFile.length(),
                    true,
                    "File uploaded successfully"
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new FileUtil.FileDownloadResponse(
                    "", "", 0, false, e.getMessage()
            ));
        } catch (IOException e) {
            return ResponseEntity.status(500).body(new FileUtil.FileDownloadResponse(
                    "", "", 0, false, "Failed to upload file: " + e.getMessage()
            ));
        }
    }

    /**
     * List all uploaded files
     */
    @GetMapping("/list")
    public ResponseEntity<List<FileUtil.FileEntry>> list() {
        try {
            List<FileUtil.FileEntry> files = fileUtil.listFiles();
            return ResponseEntity.ok(files);
        } catch (Exception e) {
            return ResponseEntity.status(500).build();
        }
    }

    /**
     * Search files by name pattern
     */
    @GetMapping("/search")
    public ResponseEntity<List<FileUtil.FileEntry>> search(@RequestParam("query") String query) {
        try {
            List<FileUtil.FileEntry> files = fileUtil.searchFiles(query);
            return ResponseEntity.ok(files);
        } catch (Exception e) {
            return ResponseEntity.status(500).build();
        }
    }

    /**
     * Download a file by filename.
     *
     * <p>The file is streamed straight from disk, so it is never fully loaded into the heap and
     * multi-gigabyte downloads succeed with a small, constant memory footprint.
     *
     * <p>{@code Range} requests are honoured ({@code Accept-Ranges: bytes}) so that clients can
     * resume interrupted downloads, fetch a tail of a huge file, or download in parallel.
     */
    @GetMapping("/download/{filename}")
    public ResponseEntity<Resource> downloadByName(@PathVariable String filename,
                                                   HttpServletRequest request) throws IOException {

        Path filePath = Paths.get(fileUtil.getStoragePath(), filename.replace('\\', '/'));

        if (!Files.isRegularFile(filePath)) {
            return ResponseEntity.notFound().build();
        }

        long fileSize = Files.size(filePath);
        MediaType contentType = MediaType.parseMediaType(getMimeType(filename));
        String contentDisposition = ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8)
                .build()
                .toString();

        String rangeHeader = request.getHeader(HttpHeaders.RANGE);
        if (rangeHeader != null && rangeHeader.startsWith(BYTES_RANGE_PREFIX)) {
            Optional<ByteRange> range = parseByteRange(rangeHeader, fileSize);
            if (range.isEmpty()) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.ACCEPT_RANGES, BYTES_UNIT)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + fileSize)
                        .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition)
                        .contentType(contentType)
                        .build();
            }

            ByteRange byteRange = range.get();
            long length = byteRange.end() - byteRange.start() + 1;
            Resource body = new RangeResource(
                    openRangeStream(filePath, byteRange.start(), length), length);

            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .header(HttpHeaders.ACCEPT_RANGES, BYTES_UNIT)
                    .header(HttpHeaders.CONTENT_RANGE,
                            "bytes " + byteRange.start() + "-" + byteRange.end() + "/" + fileSize)
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition)
                    .contentType(contentType)
                    .contentLength(length)
                    .body(body);
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.ACCEPT_RANGES, BYTES_UNIT)
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition)
                .contentType(contentType)
                .contentLength(fileSize)
                .body(new FileSystemResource(filePath));
    }

    /**
     * Opens a stream positioned at {@code start} that yields at most {@code length} bytes,
     * without buffering the skipped part of the file.
     */
    private static InputStream openRangeStream(Path filePath, long start, long length) throws IOException {
        InputStream in = Files.newInputStream(filePath);
        try {
            in.skipNBytes(start);
        } catch (IOException | RuntimeException ex) {
            in.close();
            throw ex;
        }
        return new BoundedInputStream(in, length);
    }

    /**
     * Parses the first range of a {@code Range: bytes=...} header.
     *
     * <p>Only the first range is applied: browsers and download managers that resume or
     * parallelize transfers open one connection per single range, so a multipart/byteranges
     * response does not need to be assembled. Other range units are ignored, which makes the
     * server fall back to a normal {@code 200} full-body response.
     *
     * @return the inclusive start/end offsets, or empty for a malformed range or one that lies
     *         outside the file, in which case the caller replies {@code 416} with the valid span
     */
    private static Optional<ByteRange> parseByteRange(String rangeHeader, long fileSize) {
        String spec = rangeHeader.substring(BYTES_RANGE_PREFIX.length()).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return Optional.empty();
        }

        String from = spec.substring(0, dash).trim();
        String to = spec.substring(dash + 1).trim();

        long start;
        long end;
        try {
            if (from.isEmpty()) {
                // "bytes=-N" means the last N bytes of the file
                long suffix = Long.parseLong(to);
                if (suffix <= 0) {
                    return Optional.empty();
                }
                start = Math.max(0, fileSize - suffix);
                end = fileSize - 1;
            } else {
                start = Long.parseLong(from);
                end = to.isEmpty() ? fileSize - 1 : Long.parseLong(to);
            }
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }

        if (start < 0 || start >= fileSize || end < start) {
            return Optional.empty();
        }
        return Optional.of(new ByteRange(start, Math.min(end, fileSize - 1)));
    }

    /** Inclusive byte offsets of a validated HTTP range request. */
    private record ByteRange(long start, long end) {
    }

    /** A resource over an already positioned stream whose exact length is known up front. */
    private static final class RangeResource extends InputStreamResource {

        private final long length;

        private RangeResource(InputStream inputStream, long length) {
            super(inputStream);
            this.length = length;
        }

        /**
         * {@link InputStreamResource} reports {@code -1}; exposing the real length keeps the
         * response from being sent chunked and lets proxies show accurate progress.
         */
        @Override
        public long contentLength() {
            return length;
        }
    }

    /** An {@link InputStream} that reads at most a fixed number of bytes from its delegate. */
    private static final class BoundedInputStream extends InputStream {

        private final InputStream delegate;
        private long remaining;

        private BoundedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = delegate.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int read = delegate.read(buffer, offset, (int) Math.min(length, remaining));
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(delegate.available(), remaining);
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            long skipped = delegate.skip(Math.min(n, remaining));
            remaining -= skipped;
            return skipped;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    /**
     * Delete a file by filename
     */
    @DeleteMapping("/delete/{filename}")
    public ResponseEntity<FileUtil.FileDownloadResponse> delete(@PathVariable String filename) {
        try {
            Path filePath = Paths.get(fileUtil.getStoragePath(), filename.replace('\\', '/'));
            if (Files.exists(filePath)) {
                Files.delete(filePath);
            }
            return ResponseEntity.ok(new FileUtil.FileDownloadResponse(
                    filename,
                    "application/json",
                    0,
                    true,
                    "File deleted successfully"
            ));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(new FileUtil.FileDownloadResponse(
                    "", "", 0, false, "Failed to delete file: " + e.getMessage()
            ));
        }
    }

    /**
     * Get MIME type from filename
     */
    private String getMimeType(String filename) {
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

    /**
     * Health check endpoint
     */
    @GetMapping("/health")
    public ResponseEntity<String> health() {
        return ResponseEntity.ok("OK");
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        if (bytes < 1024L * 1024 * 1024 * 1024) return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        return String.format("%.2f TB", bytes / (1024.0 * 1024 * 1024 * 1024));
    }
}
