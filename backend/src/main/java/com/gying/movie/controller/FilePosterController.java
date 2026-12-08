package com.gying.movie.controller;

import com.gying.movie.service.impl.FilePosterStore;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.util.Objects;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ETag;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.util.UrlPathHelper;

@Controller
@ConditionalOnProperty(prefix = "app.poster-files", name = {"enabled", "read-enabled"}, havingValue = "true")
public class FilePosterController {
    private static final Logger log = LoggerFactory.getLogger(FilePosterController.class);
    private static final Pattern PUBLIC_KEY = Pattern.compile("(?:mv|tv|ac|tmdb|manual)/(?:[a-z0-9_.-]+/)*[a-z0-9_.-]+\\.(?:avif|webp|jpg|jpeg|png|gif)", Pattern.CASE_INSENSITIVE);
    private static final String IMAGE_ATTRIBUTE = FilePosterController.class.getName() + ".image";
    private final FilePosterStore store;
    private final ResourceHttpRequestHandler handler;

    public FilePosterController(FilePosterStore store) throws Exception {
        this.store = store;
        this.handler = new ResourceHttpRequestHandler() {
            @Override
            protected Resource getResource(HttpServletRequest request) {
                return (Resource) request.getAttribute(IMAGE_ATTRIBUTE);
            }

            @Override
            protected MediaType getMediaType(HttpServletRequest request, Resource resource) {
                return MediaType.parseMediaType(((ImageResource) resource).image.metadata().contentType());
            }
        };
        handler.setUseLastModified(false);
        handler.afterPropertiesSet();
    }

    @RequestMapping(value = "/media/**", method = {RequestMethod.GET, RequestMethod.HEAD})
    public void read(HttpServletRequest request, HttpServletResponse response) throws IOException, ServletException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        String key = path.startsWith("/media/") ? path.substring(7) : "";
        if (!PUBLIC_KEY.matcher(key).matches() || java.util.Arrays.stream(key.split("/")).anyMatch(segment -> segment.equals(".") || segment.equals(".."))) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        FilePosterStore.Image image;
        try {
            image = store.open(key);
            try { image.verify(); }
            catch (IOException failure) {
                try { image.close(); }
                catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        } catch (NoSuchFileException absent) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        } catch (IOException unavailable) {
            log.warn("File poster read unavailable: type={}", unavailable.getClass().getSimpleName());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        }
        try (image) {
            request.setAttribute(IMAGE_ATTRIBUTE, new ImageResource(image));
            image.metadata().headers().forEach(response::setHeader);
            response.setHeader("X-Content-Type-Options", "nosniff");
            String etag = '"' + image.metadata().etag() + '"';
            long modified = image.metadata().modifiedMillis() / 1000 * 1000;
            response.setHeader("ETag", etag);
            response.setDateHeader("Last-Modified", modified);
            if (request.getHeader("If-Match") != null) {
                if (!matches(request, "If-Match", etag, true)) {
                    response.setStatus(HttpServletResponse.SC_PRECONDITION_FAILED);
                    return;
                }
            } else if (date(request, "If-Unmodified-Since") >= 0 && modified > date(request, "If-Unmodified-Since")) {
                response.setStatus(HttpServletResponse.SC_PRECONDITION_FAILED);
                return;
            }
            if (request.getHeader("If-None-Match") != null) {
                if (matches(request, "If-None-Match", etag, false)) {
                    response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                    return;
                }
            } else if (date(request, "If-Modified-Since") >= 0 && modified <= date(request, "If-Modified-Since")) {
                response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                return;
            }
            String ifRange = request.getHeader("If-Range");
            boolean ignoreRange = ifRange != null && !ifRange.equals(etag) && date(request, "If-Range") != modified;
            handler.handleRequest(new UnconditionalRequest(request, ignoreRange), response);
        } finally {
            request.removeAttribute(IMAGE_ATTRIBUTE);
        }
    }

    private static boolean matches(HttpServletRequest request, String name, String etag, boolean strong) {
        ETag selected = ETag.create(etag);
        for (String value : Collections.list(request.getHeaders(name))) {
            for (ETag requested : ETag.parse(value)) if (requested.isWildcard() || requested.compare(selected, strong)) return true;
        }
        return false;
    }

    private static long date(HttpServletRequest request, String name) {
        try { return request.getDateHeader(name); }
        catch (IllegalArgumentException invalid) { return -1; }
    }

    private static final class UnconditionalRequest extends HttpServletRequestWrapper {
        private static final Set<String> CONDITIONS = Set.of("if-match", "if-unmodified-since", "if-none-match", "if-modified-since", "if-range");
        private final boolean ignoreRange;

        private UnconditionalRequest(HttpServletRequest request, boolean ignoreRange) { super(request); this.ignoreRange = ignoreRange; }
        private boolean hidden(String name) {
            String lower = name.toLowerCase(Locale.ROOT);
            return CONDITIONS.contains(lower) || ignoreRange && lower.equals("range");
        }
        @Override
        public String getHeader(String name) { return hidden(name) ? null : super.getHeader(name); }
        @Override
        public Enumeration<String> getHeaders(String name) { return hidden(name) ? Collections.emptyEnumeration() : super.getHeaders(name); }
        @Override
        public Enumeration<String> getHeaderNames() {
            return Collections.enumeration(Collections.list(super.getHeaderNames()).stream().filter(name -> !hidden(name)).toList());
        }
        @Override
        public long getDateHeader(String name) { return hidden(name) ? -1 : super.getDateHeader(name); }
    }

    private static final class ImageResource extends AbstractResource {
        private final FilePosterStore.Image image;

        private ImageResource(FilePosterStore.Image image) { this.image = image; }

        @Override
        public String getDescription() { return "Immutable local poster representation"; }
        @Override
        public boolean exists() { return true; }
        @Override
        public boolean isReadable() { return true; }
        @Override
        public long contentLength() { return image.metadata().bytes(); }
        @Override
        public long lastModified() { return image.metadata().modifiedMillis(); }
        @Override
        public String getFilename() { return image.metadata().key().substring(image.metadata().key().lastIndexOf('/') + 1); }
        @Override
        public InputStream getInputStream() { return new ChannelInput(image.channel(), image.metadata().bytes()); }
    }

    private static final class ChannelInput extends InputStream {
        private final FileChannel channel;
        private final long length;
        private long position;

        private ChannelInput(FileChannel channel, long length) { this.channel = channel; this.length = length; }

        @Override
        public int read() throws IOException {
            byte[] value = new byte[1];
            int read = read(value, 0, 1);
            return read == -1 ? -1 : Byte.toUnsignedInt(value[0]);
        }

        @Override
        public int read(byte[] target, int offset, int count) throws IOException {
            Objects.checkFromIndexSize(offset, count, target.length);
            if (count == 0) return 0;
            if (position >= length) return -1;
            int read = channel.read(ByteBuffer.wrap(target, offset, (int) Math.min(count, length - position)), position);
            if (read < 0) throw new IOException("Poster ended before declared length");
            position += read;
            return read;
        }

        @Override
        public long skip(long count) {
            long skipped = Math.min(Math.max(count, 0), length - position);
            position += skipped;
            return skipped;
        }

        @Override
        public int available() { return (int) Math.min(length - position, Integer.MAX_VALUE); }
    }
}
