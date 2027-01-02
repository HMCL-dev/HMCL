// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.image;

import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.SnapshotParameters;
import javafx.scene.image.Image;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.paint.Color;
import org.girod.javafx.svgimage.LoaderParameters;
import org.girod.javafx.svgimage.SVGImage;
import org.girod.javafx.svgimage.SVGLoader;
import org.girod.javafx.svgimage.ScaleQuality;
import org.glavo.url.WebURL;
import org.glavo.webp.WebPImage;
import org.glavo.webp.WebPImageLoadOptions;
import org.glavo.webp.javafx.WebPFXImage;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.image.apng.Png;
import org.jackhuang.hmcl.image.apng.argb8888.Argb8888Bitmap;
import org.jackhuang.hmcl.image.apng.argb8888.Argb8888BitmapSequence;
import org.jackhuang.hmcl.image.apng.chunks.PngAnimationControl;
import org.jackhuang.hmcl.image.apng.chunks.PngFrameControl;
import org.jackhuang.hmcl.image.apng.error.PngException;
import org.jackhuang.hmcl.image.apng.error.PngIntegrityException;
import org.jackhuang.hmcl.image.internal.AnimationImageImpl;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Provides automatic image-format detection and JavaFX image decoders.
///
/// @author Glavo
@NotNullByDefault
public final class ImageLoaders {

    // ImageLoaders

    /// Loads JavaFX-supported image formats, ignoring the file-name hint.
    ///
    /// Large PNG images with positive requested dimensions are decoded with source subsampling so
    /// that the full-size pixel data is not kept in memory just to scale it down.
    public static final ImageLoader<Image> JAVAFX = (input, fileName, requestedWidth, requestedHeight, preserveRatio, smooth) -> {
        if (requestedWidth > 0 && requestedHeight > 0) {
            BufferedInputStream bufferedInput = input instanceof BufferedInputStream buffered
                    ? buffered
                    : new BufferedInputStream(input);
            int @Nullable [] pngSize = readPngSize(bufferedInput);
            if (pngSize != null) {
                int targetWidth = requestedWidth;
                int targetHeight = requestedHeight;
                if (preserveRatio) {
                    double scale = Math.min((double) requestedWidth / pngSize[0],
                            (double) requestedHeight / pngSize[1]);
                    targetWidth = Math.max(1, (int) (pngSize[0] * scale));
                    targetHeight = Math.max(1, (int) (pngSize[1] * scale));
                }
                if (pngSize[0] > targetWidth || pngSize[1] > targetHeight)
                    return loadScaledPng(bufferedInput, targetWidth, targetHeight, smooth);
            }
            input = bufferedInput;
        }

        Image image = new Image(input,
                requestedWidth, requestedHeight,
                preserveRatio, smooth);
        if (image.isError())
            throw image.getException();
        return image;
    };

    /// Number of leading PNG bytes needed to read the width and height from the mandatory IHDR chunk.
    private static final int PNG_SIZE_HEADER_LENGTH = 24;

    /// Reads the image dimensions from the start of a PNG stream and resets the stream afterwards.
    ///
    /// @param input buffered candidate stream at the start of the image data
    /// @return the width and height, or `null` if the stream does not start with a PNG header
    private static int @Nullable [] readPngSize(BufferedInputStream input) throws IOException {
        input.mark(PNG_SIZE_HEADER_LENGTH);
        byte[] header = input.readNBytes(PNG_SIZE_HEADER_LENGTH);
        input.reset();

        if (header.length < PNG_SIZE_HEADER_LENGTH
                || !Arrays.equals(header, 0, PNG_HEADER.length, PNG_HEADER, 0, PNG_HEADER.length)
                || header[12] != 'I' || header[13] != 'H' || header[14] != 'D' || header[15] != 'R')
            return null;

        int width = ByteBuffer.wrap(header, 16, Integer.BYTES).getInt();
        int height = ByteBuffer.wrap(header, 20, Integer.BYTES).getInt();
        if (width <= 0 || height <= 0)
            return null;
        return new int[]{width, height};
    }

    /// Decodes a PNG image with source subsampling and scales it to the requested size.
    ///
    /// @param input PNG stream at the start of the image data
    /// @param targetWidth the target width in pixels
    /// @param targetHeight the target height in pixels
    /// @param smooth whether to use bilinear filtering for the final scale
    /// @return the scaled image
    /// @throws IOException if no PNG reader is available or decoding fails
    private static Image loadScaledPng(InputStream input,
                                       int targetWidth, int targetHeight,
                                       boolean smooth) throws IOException {
        try (ImageInputStream imageInput = ImageIO.createImageInputStream(input)) {
            if (imageInput == null)
                throw new IOException("Failed to create image input stream");

            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("png");
            if (!readers.hasNext())
                throw new IOException("No PNG image reader is available");

            ImageReader reader = readers.next();
            try {
                reader.setInput(imageInput, true, true);

                int sourceWidth = reader.getWidth(0);
                int sourceHeight = reader.getHeight(0);
                if (sourceWidth <= 0 || sourceHeight <= 0)
                    throw new IOException("Invalid PNG dimensions");

                int subsampling = Math.max(1,
                        Math.min(sourceWidth / targetWidth, sourceHeight / targetHeight));
                ImageReadParam parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(subsampling, subsampling, 0, 0);

                BufferedImage decoded = reader.read(0, parameters);
                BufferedImage scaled = scaleImage(decoded, targetWidth, targetHeight, smooth);

                int[] pixels = scaled.getRGB(0, 0, targetWidth, targetHeight, null, 0, targetWidth);
                WritableImage image = new WritableImage(targetWidth, targetHeight);
                image.getPixelWriter().setPixels(0, 0, targetWidth, targetHeight,
                        PixelFormat.getIntArgbInstance(), pixels, 0, targetWidth);
                return image;
            } finally {
                reader.dispose();
            }
        }
    }

    /// Scales a decoded image to the target size.
    ///
    /// @param source the decoded image
    /// @param targetWidth the target width in pixels
    /// @param targetHeight the target height in pixels
    /// @param smooth whether to use bilinear filtering
    /// @return the scaled image, or `source` if it already has the target size
    private static BufferedImage scaleImage(BufferedImage source,
                                            int targetWidth, int targetHeight,
                                            boolean smooth) {
        if (source.getWidth() == targetWidth && source.getHeight() == targetHeight)
            return source;

        BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = scaled.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    smooth ? RenderingHints.VALUE_INTERPOLATION_BILINEAR
                            : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }
        return scaled;
    }

    /// Decodes WebP images, ignoring the file-name hint.
    public static final ImageLoader<Image> WEBP = (input, fileName, requestedWidth, requestedHeight, preserveRatio, smooth) -> {
        var options = new WebPImageLoadOptions(requestedWidth, requestedHeight, preserveRatio, smooth);
        return new WebPFXImage(WebPImage.read(input, options));
    };

    /// Renders SVG images, ignoring the file-name hint.
    public static final ImageLoader<Image> SVG = (input, fileName, requestedWidth, requestedHeight, preserveRatio, smooth) -> {
        String content = new String(input.readAllBytes(), StandardCharsets.UTF_8);

        LoaderParameters parameters = new LoaderParameters();
        parameters.autoStartAnimations = false;

        Supplier<Image> supplier = () -> {
            SVGImage image = SVGLoader.load(content, parameters);
            var snapshotParameters = new SnapshotParameters();
            snapshotParameters.setFill(Color.TRANSPARENT);

            if (requestedWidth <= 0. || requestedHeight <= 0.) {
                return image.toImage(snapshotParameters);
            }

            double scaleX = requestedWidth / image.getScaledWidth();
            double scaleY = requestedHeight / image.getScaledHeight();

            if (preserveRatio || scaleX == scaleY) {
                double scale = Math.min(scaleX, scaleY);
                return image.scale(scale).toImage(snapshotParameters);
            } else {
                // FIXME: Use DEFAULT_SVG_SNAPSHOT_PARAMS
                return image.toImageScaled(ScaleQuality.RENDER_QUALITY, scaleX, scaleY);
            }
        };

        Image image;

        if (Platform.isFxApplicationThread()) {
            image = supplier.get();
        } else {
            // TODO: Currently, SVGLoader.load(...) requires the javafx.swing module if it operates on a non-JavaFX thread.
            image = CompletableFuture.supplyAsync(supplier, Schedulers.javafx()).get();
        }

        return image;
    };

    /// Decodes PNG images and animations.
    public static final ImageLoader<Image> APNG = (input, fileName, requestedWidth, requestedHeight, preserveRatio, smooth) -> {
        try {
            var sequence = Png.readArgb8888BitmapSequence(input);

            final int width = sequence.header.width;
            final int height = sequence.header.height;

            boolean doScale;
            if (requestedWidth > 0 && requestedHeight > 0
                    && (requestedWidth != width || requestedHeight != height)) {
                doScale = true;

                if (preserveRatio) {
                    double scaleX = (double) requestedWidth / width;
                    double scaleY = (double) requestedHeight / height;
                    double scale = Math.min(scaleX, scaleY);

                    requestedWidth = (int) (width * scale);
                    requestedHeight = (int) (height * scale);
                }
            } else {
                doScale = false;
            }

            if (sequence.isAnimated()) {
                try {
                    return toImage(sequence, doScale, requestedWidth, requestedHeight);
                } catch (Throwable e) {
                    LOG.warning("Failed to load animated image", e);
                }
            }

            Argb8888Bitmap defaultImage = sequence.defaultImage;
            int targetWidth;
            int targetHeight;
            int[] pixels;
            if (doScale) {
                targetWidth = requestedWidth;
                targetHeight = requestedHeight;
                pixels = scale(defaultImage.array(),
                        defaultImage.width(), defaultImage.height(),
                        targetWidth, targetHeight);
            } else {
                targetWidth = defaultImage.width();
                targetHeight = defaultImage.height();
                pixels = defaultImage.array();
            }

            WritableImage image = new WritableImage(targetWidth, targetHeight);
            image.getPixelWriter().setPixels(0, 0, targetWidth, targetHeight,
                    PixelFormat.getIntArgbInstance(), pixels,
                    0, targetWidth);
            return image;
        } catch (PngException e) {
            throw new IOException(e);
        }
    };

    /// Loads images by file extension or URL response media type, then by data signature.
    ///
    /// Known extensions and media types take precedence over the encoded data.
    /// Unrecognized hints trigger inspection of up to [#HEADER_BUFFER_SIZE] leading
    /// bytes; if no specialized decoder is identified, [#JAVAFX] is used. URL
    /// loading uses the response media type rather than the URL's file extension.
    /// Media types are matched without regard to case or parameters.
    ///
    /// All loading methods close their input streams on both success and failure.
    /// Scaling options are passed unchanged to the selected decoder.
    public static final ImageLoader<Image> DEFAULT = new ImageLoader<>() {

        /// Selects a specialized decoder from a stream prefix, falling back to [ImageLoaders#JAVAFX].
        ///
        /// On success the buffered stream is reset so the decoder receives the prefix too.
        ///
        /// @param input the buffered stream at the start of the image data
        /// @return the selected decoder
        /// @throws IOException if reading or resetting the stream fails
        private static ImageLoader<Image> detectLoader(BufferedInputStream input) throws IOException {
            input.mark(HEADER_BUFFER_SIZE);
            byte[] headerBuffer = input.readNBytes(HEADER_BUFFER_SIZE);
            input.reset();
            @Nullable ImageLoader<Image> loader = guessLoader(headerBuffer);
            return loader == null ? JAVAFX : loader;
        }

        /// Selects a decoder by case-insensitive file extension, then by signature,
        /// and closes the supplied stream on both success and failure.
        @Override
        public Image load(InputStream input, String fileName,
                          int requestedWidth, int requestedHeight,
                          boolean preserveRatio, boolean smooth) throws Exception {
            try (var bufferedInput = new BufferedInputStream(input)) {
                String ext = FileUtils.getExtension(fileName).toLowerCase(Locale.ROOT);
                @Nullable ImageLoader<Image> loader = EXT_TO_LOADER.get(ext);
                if (loader == null)
                    loader = DEFAULT_EXTS.contains(ext) ? JAVAFX : detectLoader(bufferedInput);
                return loader.load(bufferedInput, fileName,
                        requestedWidth, requestedHeight, preserveRatio, smooth);
            }
        }

        /// Follows HTTP redirects and selects a decoder by response media type,
        /// then by signature. Missing or unknown media types trigger signature
        /// detection; the response stream is closed on both success and failure.
        @Override
        public Image load(WebURL url,
                          int requestedWidth, int requestedHeight,
                          boolean preserveRatio, boolean smooth) throws Exception {
            URLConnection connection = NetworkUtils.createConnection(url);
            if (connection instanceof HttpURLConnection httpConnection)
                connection = NetworkUtils.resolveConnection(httpConnection);

            try (var input = new BufferedInputStream(connection.getInputStream())) {
                @Nullable String contentType = connection.getContentType();
                String mediaType = contentType == null ? ""
                        : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                @Nullable ImageLoader<Image> loader = CONTENT_TYPE_TO_LOADER.get(mediaType);
                if (loader == null)
                    loader = DEFAULT_CONTENT_TYPES.contains(mediaType) ? JAVAFX : detectLoader(input);

                String path = connection.getURL().getPath();
                String fileName = path.substring(path.lastIndexOf('/') + 1);
                return loader.load(input, fileName,
                        requestedWidth, requestedHeight, preserveRatio, smooth);
            }
        }
    };

    /// Specialized decoders indexed by lowercase file extension, without the leading dot.
    public static final @Unmodifiable Map<String, ImageLoader<Image>> EXT_TO_LOADER = Map.of(
            "webp", WEBP,
            "svg", SVG,
            "apng", APNG
    );

    /// Specialized decoders indexed by lowercase media type, without parameters.
    public static final @Unmodifiable Map<String, ImageLoader<Image>> CONTENT_TYPE_TO_LOADER = Map.of(
            "image/webp", WEBP,
            "image/svg+xml", SVG,
            "image/apng", APNG
    );

    /// File extensions that select [#JAVAFX] without inspecting the data signature.
    public static final @Unmodifiable Set<String> DEFAULT_EXTS = Set.of(
            "jpg", "jpeg", "bmp", "gif"
    );

    /// Media types that select [#JAVAFX] without inspecting the data signature.
    public static final @Unmodifiable Set<String> DEFAULT_CONTENT_TYPES = Set.of(
            "image/jpeg", "image/bmp", "image/gif"
    );

    // ------

    /// Maximum number of leading bytes inspected when selecting an image loader.
    public static final int HEADER_BUFFER_SIZE = 1024;

    private static final byte[] RIFF_HEADER = {'R', 'I', 'F', 'F'};
    private static final byte[] WEBP_HEADER = {'W', 'E', 'B', 'P'};

    public static boolean isWebP(byte[] headerBuffer) {
        return headerBuffer.length > 12
                && Arrays.equals(headerBuffer, 0, 4, RIFF_HEADER, 0, 4)
                && Arrays.equals(headerBuffer, 8, 12, WEBP_HEADER, 0, 4);
    }

    /// ASCII local name of an SVG document element.
    private static final String SVG_ELEMENT_NAME = "svg";

    /// ASCII prefix of an XML comment.
    private static final String XML_COMMENT_START = "<!--";

    /// ASCII suffix of an XML comment.
    private static final String XML_COMMENT_END = "-->";

    /// ASCII prefix of an XML processing instruction.
    private static final String XML_PROCESSING_INSTRUCTION_START = "<?";

    /// ASCII suffix of an XML processing instruction.
    private static final String XML_PROCESSING_INSTRUCTION_END = "?>";

    /// Case-sensitive ASCII prefix of an XML document type declaration.
    private static final String XML_DOCTYPE_START = "<!DOCTYPE";

    /// Returns whether the supplied prefix identifies an SVG XML document.
    ///
    /// An optional UTF-8 byte-order mark, XML whitespace, comments, processing
    /// instructions, and a document type declaration may precede the document
    /// element. The method identifies the document element only; it does not
    /// validate the remainder of the XML document. XML markup must use its
    /// ASCII byte representation; UTF-16 and UTF-32 prefixes are not recognized.
    ///
    /// @param headerBuffer leading bytes of the candidate image
    /// @return whether the first XML document element is `svg`
    public static boolean isSVG(byte[] headerBuffer) {
        int offset = hasUtf8ByteOrderMark(headerBuffer) ? 3 : 0;

        while (true) {
            offset = skipXmlWhitespace(headerBuffer, offset);

            if (isSvgElementStart(headerBuffer, offset))
                return true;

            if (matchesAscii(headerBuffer, offset, XML_COMMENT_START)) {
                offset = indexAfterAscii(
                        headerBuffer,
                        offset + XML_COMMENT_START.length(),
                        XML_COMMENT_END
                );
            } else if (matchesAscii(headerBuffer, offset, XML_PROCESSING_INSTRUCTION_START)) {
                offset = indexAfterAscii(
                        headerBuffer,
                        offset + XML_PROCESSING_INSTRUCTION_START.length(),
                        XML_PROCESSING_INSTRUCTION_END
                );
            } else if (isDoctypeStart(headerBuffer, offset)) {
                offset = skipDoctype(headerBuffer, offset);
            } else {
                return false;
            }

            if (offset < 0)
                return false;
        }
    }

    /// Returns whether the byte array starts with a UTF-8 byte-order mark.
    ///
    /// @param data bytes to inspect
    /// @return whether `data` begins with `EF BB BF`
    private static boolean hasUtf8ByteOrderMark(byte[] data) {
        return svgScanLimit(data) >= 3
                && data[0] == (byte) 0xef
                && data[1] == (byte) 0xbb
                && data[2] == (byte) 0xbf;
    }

    /// Returns the bounded length available to SVG detection.
    ///
    /// @param data source bytes
    /// @return the lesser of the array length and [#HEADER_BUFFER_SIZE]
    private static int svgScanLimit(byte[] data) {
        return Math.min(data.length, HEADER_BUFFER_SIZE);
    }

    /// Skips XML whitespace from an array offset.
    ///
    /// @param data  source bytes
    /// @param start inclusive offset at which to begin
    /// @return the first offset that does not contain XML whitespace
    private static int skipXmlWhitespace(byte[] data, int start) {
        int limit = svgScanLimit(data);
        while (start < limit && isXmlWhitespace(data[start]))
            start++;
        return start;
    }

    /// Returns whether an SVG document-element qualified name begins at an array offset.
    ///
    /// @param data  source bytes
    /// @param start offset of a possible element opening delimiter
    /// @return whether the unprefixed or prefixed element has the local name `svg`
    private static boolean isSvgElementStart(byte[] data, int start) {
        int limit = svgScanLimit(data);
        if (start < 0 || start >= limit || data[start] != '<')
            return false;

        int nameStart = start + 1;
        int localNameStart = nameStart;
        boolean hasPrefix = false;

        for (int index = nameStart; index < limit; index++) {
            byte value = data[index];
            if (value == '>' || isXmlWhitespace(value)
                    || value == '/' && index + 1 < limit && data[index + 1] == '>') {
                return index - localNameStart == SVG_ELEMENT_NAME.length()
                        && matchesAscii(data, localNameStart, SVG_ELEMENT_NAME);
            }

            if (value == ':') {
                if (hasPrefix || index == nameStart)
                    return false;
                hasPrefix = true;
                localNameStart = index + 1;
                continue;
            }

            boolean nameStartCharacter = index == nameStart || index == localNameStart;
            if (nameStartCharacter
                    ? !isAsciiXmlNameStart(value)
                    : !isAsciiXmlNamePart(value)) {
                return false;
            }
        }

        return false;
    }

    /// Returns whether a byte can begin an ASCII XML name component.
    ///
    /// @param value byte to inspect
    /// @return whether the byte is an ASCII letter or underscore
    private static boolean isAsciiXmlNameStart(byte value) {
        return value >= 'A' && value <= 'Z'
                || value >= 'a' && value <= 'z'
                || value == '_';
    }

    /// Returns whether a byte can continue an ASCII XML name component.
    ///
    /// @param value byte to inspect
    /// @return whether the byte is accepted after the first name character
    private static boolean isAsciiXmlNamePart(byte value) {
        return isAsciiXmlNameStart(value)
                || value >= '0' && value <= '9'
                || value == '-'
                || value == '.';
    }

    /// Returns whether an XML document type declaration begins at an offset.
    ///
    /// @param data  source bytes
    /// @param start offset of a possible declaration
    /// @return whether the case-sensitive keyword is followed by XML whitespace
    private static boolean isDoctypeStart(byte[] data, int start) {
        int keywordEnd = start + XML_DOCTYPE_START.length();
        return matchesAscii(data, start, XML_DOCTYPE_START)
                && keywordEnd < svgScanLimit(data)
                && isXmlWhitespace(data[keywordEnd]);
    }

    /// Skips an XML document type declaration, including its internal subset.
    ///
    /// Quoted values, comments, and processing instructions are ignored while
    /// locating the declaration-closing `>`.
    ///
    /// @param data  source bytes
    /// @param start offset of the `<!DOCTYPE` prefix
    /// @return the offset after the declaration, or `-1` if it is incomplete
    private static int skipDoctype(byte[] data, int start) {
        int internalSubsetDepth = 0;
        byte quote = 0;
        int limit = svgScanLimit(data);

        for (int index = start + XML_DOCTYPE_START.length(); index < limit; index++) {
            byte value = data[index];

            if (quote != 0) {
                if (value == quote)
                    quote = 0;
                continue;
            }

            if (value == '\'' || value == '"') {
                quote = value;
                continue;
            }

            if (matchesAscii(data, index, XML_COMMENT_START)) {
                int commentEnd = indexAfterAscii(
                        data,
                        index + XML_COMMENT_START.length(),
                        XML_COMMENT_END
                );
                if (commentEnd < 0)
                    return -1;
                index = commentEnd - 1;
                continue;
            }

            if (matchesAscii(data, index, XML_PROCESSING_INSTRUCTION_START)) {
                int instructionEnd = indexAfterAscii(
                        data,
                        index + XML_PROCESSING_INSTRUCTION_START.length(),
                        XML_PROCESSING_INSTRUCTION_END
                );
                if (instructionEnd < 0)
                    return -1;
                index = instructionEnd - 1;
                continue;
            }

            if (value == '[') {
                internalSubsetDepth++;
            } else if (value == ']' && internalSubsetDepth > 0) {
                internalSubsetDepth--;
            } else if (value == '>' && internalSubsetDepth == 0) {
                return index + 1;
            }
        }

        return -1;
    }

    /// Finds an ASCII sequence in a byte array.
    ///
    /// @param data       source bytes
    /// @param start      inclusive offset at which to begin searching
    /// @param asciiValue ASCII sequence to find
    /// @return the offset after the first match, or `-1` if no match exists
    private static int indexAfterAscii(byte[] data, int start, String asciiValue) {
        int lastStart = svgScanLimit(data) - asciiValue.length();
        for (int index = start; index <= lastStart; index++) {
            if (matchesAscii(data, index, asciiValue))
                return index + asciiValue.length();
        }
        return -1;
    }

    /// Compares an ASCII string with bytes at an array offset.
    ///
    /// @param data       source bytes
    /// @param start      offset at which to compare
    /// @param asciiValue ASCII sequence to compare
    /// @return whether the complete sequence matches
    private static boolean matchesAscii(byte[] data, int start, String asciiValue) {
        if (start < 0 || start > svgScanLimit(data) - asciiValue.length())
            return false;

        for (int index = 0; index < asciiValue.length(); index++) {
            if (Byte.toUnsignedInt(data[start + index]) != asciiValue.charAt(index))
                return false;
        }
        return true;
    }

    /// Returns whether a byte is XML whitespace.
    ///
    /// @param value byte to inspect
    /// @return whether the byte is space, tab, carriage return, or line feed
    private static boolean isXmlWhitespace(byte value) {
        return value == ' ' || value == '\t' || value == '\r' || value == '\n';
    }

    private static final byte[] PNG_HEADER = {
            (byte) 0x89, (byte) 0x50, (byte) 0x4e, (byte) 0x47,
            (byte) 0x0d, (byte) 0x0a, (byte) 0x1a, (byte) 0x0a,
    };

    private record PngChunkHeader(int length, int chunkType) {
        private static final int IDAT_HEADER = 0x49444154;
        private static final int acTL_HEADER = 0x6163544c;

        private static @Nullable PngChunkHeader readHeader(ByteBuffer headerBuffer) {
            if (headerBuffer.remaining() < 8)
                return null;

            int length = headerBuffer.getInt();
            int chunkType = headerBuffer.getInt();

            return new PngChunkHeader(length, chunkType);
        }
    }

    public static boolean isApng(byte[] headerBuffer) {
        if (headerBuffer.length <= 20)
            return false;

        if (!Arrays.equals(
                headerBuffer, 0, 8,
                PNG_HEADER, 0, 8))
            return false;


        ByteBuffer buffer = ByteBuffer.wrap(headerBuffer, 8, headerBuffer.length - 8);

        @Nullable PngChunkHeader header;
        while ((header = PngChunkHeader.readHeader(buffer)) != null) {
            // https://wiki.mozilla.org/APNG_Specification#Structure
            // To be recognized as an APNG, an `acTL` chunk must appear in the stream before any `IDAT` chunks.
            // The `acTL` structure is described below.
            if (header.chunkType == PngChunkHeader.IDAT_HEADER)
                break;

            if (header.chunkType == PngChunkHeader.acTL_HEADER)
                return true;

            final int numBytes = header.length + 4;

            if (buffer.remaining() > numBytes)
                buffer.position(buffer.position() + numBytes);
            else
                break;
        }

        return false;
    }

    public static @Nullable ImageLoader<Image> guessLoader(byte[] headerBuffer) {
        if (isWebP(headerBuffer))
            return WEBP;
        if (isApng(headerBuffer))
            return APNG;
        if (isSVG(headerBuffer))
            return SVG;
        return null;
    }

    // APNG

    private static int[] scale(int[] pixels,
                               int sourceWidth, int sourceHeight,
                               int targetWidth, int targetHeight) {
        assert pixels.length == sourceWidth * sourceHeight;

        double xScale = ((double) sourceWidth) / targetWidth;
        double yScale = ((double) sourceHeight) / targetHeight;

        int[] result = new int[targetWidth * targetHeight];

        for (int row = 0; row < targetHeight; row++) {
            for (int col = 0; col < targetWidth; col++) {
                int sourceX = (int) (col * xScale);
                int sourceY = (int) (row * yScale);
                int color = pixels[sourceY * sourceWidth + sourceX];

                result[row * targetWidth + col] = color;
            }
        }

        return result;
    }

    private static Image toImage(Argb8888BitmapSequence sequence,
                                 boolean doScale,
                                 int targetWidth, int targetHeight) throws PngException {
        final int width = sequence.header.width;
        final int height = sequence.header.height;

        List<Argb8888BitmapSequence.Frame> frames = sequence.getAnimationFrames();

        var framePixels = new int[frames.size()][];
        var durations = new int[framePixels.length];

        int[] buffer = new int[Math.multiplyExact(width, height)];
        for (int frameIndex = 0; frameIndex < frames.size(); frameIndex++) {
            var frame = frames.get(frameIndex);
            PngFrameControl control = frame.control();

            if (frameIndex == 0 && (
                    control.xOffset != 0 || control.yOffset != 0
                            || control.width != width || control.height != height)) {
                throw new PngIntegrityException("Invalid first frame: " + control);
            }

            if (control.xOffset < 0 || control.yOffset < 0
                    || width < 0 || height < 0
                    || control.xOffset + control.width > width
                    || control.yOffset + control.height > height
                    || control.delayNumerator < 0 || control.delayDenominator < 0
            ) {
                throw new PngIntegrityException("Invalid frame control: " + control);
            }

            int[] currentFrameBuffer = buffer.clone();
            if (control.blendOp == 0) {
                for (int row = 0; row < control.height; row++) {
                    System.arraycopy(frame.bitmap().array(),
                            row * control.width,
                            currentFrameBuffer,
                            (control.yOffset + row) * width + control.xOffset,
                            control.width);
                }
            } else if (control.blendOp == 1) {
                // APNG_BLEND_OP_OVER - Alpha blending
                for (int row = 0; row < control.height; row++) {
                    for (int col = 0; col < control.width; col++) {
                        int srcIndex = row * control.width + col;
                        int dstIndex = (control.yOffset + row) * width + control.xOffset + col;

                        int srcPixel = frame.bitmap().array()[srcIndex];
                        int dstPixel = currentFrameBuffer[dstIndex];

                        int srcAlpha = (srcPixel >>> 24) & 0xFF;
                        if (srcAlpha == 0) {
                            continue;
                        } else if (srcAlpha == 255) {
                            currentFrameBuffer[dstIndex] = srcPixel;
                        } else {
                            int srcR = (srcPixel >>> 16) & 0xFF;
                            int srcG = (srcPixel >>> 8) & 0xFF;
                            int srcB = srcPixel & 0xFF;

                            int dstAlpha = (dstPixel >>> 24) & 0xFF;
                            int dstR = (dstPixel >>> 16) & 0xFF;
                            int dstG = (dstPixel >>> 8) & 0xFF;
                            int dstB = dstPixel & 0xFF;

                            int invSrcAlpha = 255 - srcAlpha;

                            int outAlpha = srcAlpha + (dstAlpha * invSrcAlpha + 127) / 255;
                            int outR, outG, outB;

                            if (outAlpha == 0) {
                                outR = outG = outB = 0;
                            } else {
                                outR = (srcR * srcAlpha + dstR * dstAlpha * invSrcAlpha / 255 + outAlpha / 2) / outAlpha;
                                outG = (srcG * srcAlpha + dstG * dstAlpha * invSrcAlpha / 255 + outAlpha / 2) / outAlpha;
                                outB = (srcB * srcAlpha + dstB * dstAlpha * invSrcAlpha / 255 + outAlpha / 2) / outAlpha;
                            }

                            outAlpha = Math.min(outAlpha, 255);
                            outR = Math.min(outR, 255);
                            outG = Math.min(outG, 255);
                            outB = Math.min(outB, 255);

                            currentFrameBuffer[dstIndex] = (outAlpha << 24) | (outR << 16) | (outG << 8) | outB;
                        }
                    }
                }
            } else {
                throw new PngIntegrityException("Unsupported blendOp " + control.blendOp + " at frame " + frameIndex);
            }

            if (doScale)
                framePixels[frameIndex] = scale(currentFrameBuffer,
                        width, height,
                        targetWidth, targetHeight);
            else
                framePixels[frameIndex] = currentFrameBuffer;

            if (control.delayNumerator == 0) {
                durations[frameIndex] = 10;
            } else {
                int durationsMills = 1000 * control.delayNumerator;
                if (control.delayDenominator == 0)
                    durationsMills /= 100;
                else
                    durationsMills /= control.delayDenominator;

                durations[frameIndex] = durationsMills;
            }

            switch (control.disposeOp) {
                case 0:  // APNG_DISPOST_OP_NONE
                    System.arraycopy(currentFrameBuffer, 0, buffer, 0, currentFrameBuffer.length);
                    break;
                case 1: // APNG_DISPOSE_OP_BACKGROUND
                    for (int row = 0; row < control.height; row++) {
                        int fromIndex = (control.yOffset + row) * width + control.xOffset;
                        Arrays.fill(buffer, fromIndex, fromIndex + control.width, 0);
                    }
                    break;
                case 2: // APNG_DISPOSE_OP_PREVIOUS
                    // Do nothing, keep the previous frame.
                    break;
                default:
                    throw new PngIntegrityException("Unsupported disposeOp " + control.disposeOp + " at frame " + frameIndex);
            }
        }

        @Nullable PngAnimationControl animationControl = sequence.getAnimationControl();
        int cycleCount;
        if (animationControl != null) {
            cycleCount = animationControl.numPlays();
            if (cycleCount == 0)
                cycleCount = Timeline.INDEFINITE;
        } else {
            cycleCount = Timeline.INDEFINITE;
        }

        if (doScale)
            return new AnimationImageImpl(targetWidth, targetHeight, framePixels, durations, cycleCount);
        else
            return new AnimationImageImpl(width, height, framePixels, durations, cycleCount);
    }

    private static int[] rgbaToArgb(ByteBuffer rgba) {
        int pixelCount = rgba.remaining() / 4;
        int[] argb = new int[pixelCount];
        for (int i = 0; i < pixelCount; i++) {
            int r = rgba.get() & 0xFF;
            int g = rgba.get() & 0xFF;
            int b = rgba.get() & 0xFF;
            int a = rgba.get() & 0xFF;
            argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        return argb;
    }

    /// Prevents instantiation.
    private ImageLoaders() {
    }
}
