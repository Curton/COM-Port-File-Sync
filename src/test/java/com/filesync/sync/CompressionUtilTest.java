package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Tests for CompressionUtil smart compression detection. */
class CompressionUtilTest {

    @Test
    void isTextExtensionClassifiesFilenames() {
        Object[][] cases = {
            {"file.txt", true},
            {"file.java", true},
            {"file.xml", true},
            {"file.json", true},
            {"file.html", true},
            {"file.js", true},
            {"file.py", true},
            {"file.md", true},
            {"file.yaml", true},
            {"file.yml", true},
            {"file.css", true},
            {"file.sql", true},
            {"file.log", true},
            {"file.csv", true},
            {"FILE.TXT", true},
            {"File.Txt", true},
            {"file.jpg", false},
            {"file.mp3", false},
            {"file.zip", false},
            {"file.pdf", false},
            {"file.docx", false},
            {"file.xlsx", false},
            {"file.png", false},
            {"file.gif", false},
            {null, false},
            {"", false},
            {"noextension", false},
            {".hidden", false},
            {"trailing.", false},
        };
        for (Object[] c : cases) {
            assertEquals(
                    c[1],
                    CompressionUtil.isTextExtension((String) c[0]),
                    "unexpected classification for " + c[0]);
        }
    }

    @Test
    void isCompressedExtensionClassifiesFilenames() {
        Object[][] cases = {
            {"file.zip", true},
            {"file.gz", true},
            {"file.bz2", true},
            {"file.7z", true},
            {"file.rar", true},
            {"file.tar", true},
            {"file.jpg", true},
            {"file.jpeg", true},
            {"file.png", true},
            {"file.gif", true},
            {"file.webp", true},
            {"file.mp3", true},
            {"file.mp4", true},
            {"file.avi", true},
            {"file.mkv", true},
            {"file.pdf", true},
            {"file.docx", true},
            {"file.xlsx", true},
            {"file.pptx", true},
            {"file.txt", false},
            {"file.java", false},
            {"file.md", false},
            {"file.csv", false},
        };
        for (Object[] c : cases) {
            assertEquals(
                    c[1],
                    CompressionUtil.isCompressedExtension((String) c[0]),
                    "unexpected classification for " + c[0]);
        }
    }

    @Test
    void calculateEntropyForRandomData() {
        byte[] randomData = new byte[1000];
        for (int i = 0; i < randomData.length; i++) {
            randomData[i] = (byte) (Math.random() * 256);
        }
        double entropy = CompressionUtil.calculateEntropy(randomData);
        assertTrue(entropy > 7.0, "Random data should have high entropy, got: " + entropy);
    }

    @Test
    void calculateEntropyForUniformDataIsZero() {
        assertEquals(
                0.0,
                CompressionUtil.calculateEntropy(new byte[1000]),
                "Zero data should have zero entropy");
        assertEquals(
                0.0,
                CompressionUtil.calculateEntropy(new byte[] {42}),
                "Single byte data should have zero entropy");
    }

    @Test
    void calculateEntropyForEmptyData() {
        double entropyEmpty = CompressionUtil.calculateEntropy(new byte[] {});
        double entropyNull = CompressionUtil.calculateEntropy(null);
        assertEquals(0.0, entropyEmpty);
        assertEquals(0.0, entropyNull);
    }

    @Test
    void calculateEntropyForStructuredText() {
        String text = "Hello, World! This is a test string with repeated words. ";
        text = text.repeat(100);
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        double entropy = CompressionUtil.calculateEntropy(data);
        assertTrue(entropy < 6.0, "Structured text should have lower entropy, got: " + entropy);
    }

    @Test
    void isLikelyBinaryContentDetectsBinary() {
        byte[] binaryData = new byte[1000];
        for (int i = 0; i < binaryData.length; i++) {
            binaryData[i] = 0;
        }
        assertTrue(
                CompressionUtil.isLikelyBinaryContent(binaryData),
                "Null bytes should indicate binary");

        binaryData = new byte[1000];
        for (int i = 0; i < binaryData.length; i++) {
            binaryData[i] = (byte) 0xFF;
        }
        assertFalse(
                CompressionUtil.isLikelyBinaryContent(binaryData),
                "0xFF bytes are valid Latin-1 text chars, not binary");
    }

    @Test
    void isLikelyBinaryContentAcceptsText() {
        byte[] textData =
                "Hello, World!\nThis is a test.\r\nWith multiple lines."
                        .getBytes(StandardCharsets.UTF_8);
        assertFalse(
                CompressionUtil.isLikelyBinaryContent(textData),
                "Normal text should not be binary");

        byte[] asciiOnly = new byte[1000];
        for (int i = 0; i < asciiOnly.length; i++) {
            asciiOnly[i] = (byte) ('A' + (i % 26));
        }
        assertFalse(
                CompressionUtil.isLikelyBinaryContent(asciiOnly),
                "ASCII letters should not be binary");
    }

    @Test
    void isLikelyBinaryContentHandlesEdgeCases() {
        assertFalse(CompressionUtil.isLikelyBinaryContent(new byte[] {}));
        assertFalse(CompressionUtil.isLikelyBinaryContent(null));
    }

    @Test
    void isCompressedDetectsGzipData() {
        byte[] gzipData = new byte[] {0x1f, (byte) 0x8b, 0x08, 0x00};
        assertTrue(CompressionUtil.isCompressed(gzipData));

        byte[] notGzip = "Not compressed".getBytes(StandardCharsets.UTF_8);
        assertFalse(CompressionUtil.isCompressed(notGzip));

        assertFalse(CompressionUtil.isCompressed(null));
        assertFalse(CompressionUtil.isCompressed(new byte[] {0x1f}));
        assertFalse(CompressionUtil.isCompressed(new byte[] {}));
    }

    @Test
    void compressAndDecompressRoundTrip() throws IOException {
        String original = "This is some test content that should compress well.";
        byte[] data = original.getBytes(StandardCharsets.UTF_8);

        byte[] compressed = CompressionUtil.compress(data);
        assertNotEquals(
                data.length, compressed.length, "Compressed data should be different length");

        byte[] decompressed = CompressionUtil.decompress(compressed);
        assertEquals(original, new String(decompressed, StandardCharsets.UTF_8));
    }

    @Test
    void compressAndDecompressHandleNullAndEmptyInput() throws IOException {
        assertNull(CompressionUtil.compress(null));
        assertArrayEquals(new byte[] {}, CompressionUtil.compress(new byte[] {}));
        assertNull(CompressionUtil.decompress(null));
        assertArrayEquals(new byte[] {}, CompressionUtil.decompress(new byte[] {}));
    }

    @Test
    void decompressIfNeededOnlyDecompressesWhenFlagSet() throws IOException {
        String original = "Test content for decompression check";
        byte[] data = original.getBytes(StandardCharsets.UTF_8);
        byte[] compressed = CompressionUtil.compress(data);

        byte[] decompressed = CompressionUtil.decompressIfNeeded(compressed, true);
        assertEquals(original, new String(decompressed, StandardCharsets.UTF_8));

        byte[] notDecompressed = CompressionUtil.decompressIfNeeded(compressed, false);
        assertArrayEquals(compressed, notDecompressed, "Should not decompress when flag is false");

        // Flag set but payload lacks the GZIP magic: returned untouched, never fed to
        // GZIPInputStream.
        byte[] plain = "plain bytes".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(
                plain,
                CompressionUtil.decompressIfNeeded(plain, true),
                "non-GZIP data must be passed through even when the flag is set");
    }

    @Test
    void isCompressedRequiresBothMagicBytes() {
        assertFalse(CompressionUtil.isCompressed(new byte[] {0x1f, 0x00}));
        assertFalse(CompressionUtil.isCompressed(new byte[] {0x00, (byte) 0x8b}));
        assertTrue(CompressionUtil.isCompressed(new byte[] {0x1f, (byte) 0x8b}));
    }

    @Test
    void decompressTruncatedReturnsNullForNullInput() throws IOException {
        assertNull(CompressionUtil.decompressTruncated(null));
    }

    @Test
    void hasHighCompressionPotentialRejectsPoorlyCompressiblePrintableData() {
        // High-byte (0x80-0xFF) pseudo-random payload with an unknown extension: those bytes are
        // treated as text, so the trial compression decides, and its ratio stays above 85%.
        byte[] highByteRandom = new byte[4000];
        java.util.Random rng = new java.util.Random(20260101L);
        for (int i = 0; i < highByteRandom.length; i++) {
            highByteRandom[i] = (byte) (128 + rng.nextInt(128));
        }

        assertFalse(CompressionUtil.hasHighCompressionPotential("data.unknown", highByteRandom));
        assertTrue(CompressionUtil.estimateCompressionRatio(highByteRandom) >= 0.85);
    }

    @Test
    void compressIfBeneficialForCompressedExtension() throws IOException {
        byte[] data = "Some test content".getBytes(StandardCharsets.UTF_8);

        CompressionUtil.CompressedData result =
                CompressionUtil.compressIfBeneficial("file.zip", data);
        assertFalse(result.isCompressed(), "Should not compress already compressed formats");

        result = CompressionUtil.compressIfBeneficial("file.jpg", data);
        assertFalse(result.isCompressed(), "Should not compress JPG files");

        result = CompressionUtil.compressIfBeneficial("file.mp3", data);
        assertFalse(result.isCompressed(), "Should not compress MP3 files");

        result = CompressionUtil.compressIfBeneficial("file.pdf", data);
        assertFalse(result.isCompressed(), "Should not compress PDF files");
    }

    @Test
    void compressIfBeneficialForTextExtension() throws IOException {
        byte[] data =
                "This is a long test string with repetitive content. "
                        .repeat(50)
                        .getBytes(StandardCharsets.UTF_8);

        CompressionUtil.CompressedData result =
                CompressionUtil.compressIfBeneficial("file.txt", data);
        assertTrue(
                result.isCompressed(), "Text files with repetitive content should be compressed");
        assertTrue(result.getData().length < data.length, "Compressed data should be smaller");

        byte[] randomishData = new byte[1000];
        for (int i = 0; i < randomishData.length; i++) {
            randomishData[i] = (byte) (Math.random() * 256);
        }
        result = CompressionUtil.compressIfBeneficial("file.java", randomishData);
        assertFalse(result.isCompressed(), "High-entropy data gains nothing from gzip");
        assertArrayEquals(randomishData, result.getData());
    }

    @Test
    void compressIfBeneficialSkipsSmallFiles() throws IOException {
        byte[] smallData = "Hi".getBytes(StandardCharsets.UTF_8);

        CompressionUtil.CompressedData result =
                CompressionUtil.compressIfBeneficial("file.txt", smallData);
        assertFalse(
                result.isCompressed(),
                "Small files under trial threshold should not be trial-compressed");
    }

    @Test
    void compressIfBeneficialHandlesNullInput() throws IOException {
        CompressionUtil.CompressedData result = CompressionUtil.compressIfBeneficial(null, null);
        assertFalse(result.isCompressed());
        assertNull(result.getData());

        result = CompressionUtil.compressIfBeneficial("file.txt", null);
        assertFalse(result.isCompressed());
        assertNull(result.getData());
    }

    @Test
    void compressIfBeneficialHandlesEmptyInput() throws IOException {
        CompressionUtil.CompressedData result =
                CompressionUtil.compressIfBeneficial("file.txt", new byte[] {});
        assertFalse(result.isCompressed());
        assertArrayEquals(new byte[] {}, result.getData());
    }

    @ParameterizedTest
    @MethodSource("hasHighCompressionPotentialClassifiesContent")
    void hasHighCompressionPotentialClassifiesContent(
            String fileName, byte[] data, boolean expected) {
        assertEquals(
                expected,
                CompressionUtil.hasHighCompressionPotential(fileName, data),
                "unexpected potential for " + fileName);
    }

    private static Stream<Arguments> hasHighCompressionPotentialClassifiesContent() {
        byte[] zeros = new byte[1000];
        byte[] highEntropy = new byte[2000];
        new java.util.Random(42).nextBytes(highEntropy);
        byte[] moreHighEntropy = new byte[2000];
        new java.util.Random(1337).nextBytes(moreHighEntropy);
        byte[] textData =
                "Hello World\nThis is a test file.\nWith some content.\n"
                        .repeat(100)
                        .getBytes(StandardCharsets.UTF_8);
        byte[] smallData = "Small".getBytes(StandardCharsets.UTF_8);
        byte[] repetitiveData = "AAAA".repeat(500).getBytes(StandardCharsets.UTF_8);
        return Stream.of(
                Arguments.of("file.zip", zeros, false),
                Arguments.of("file.jpg", zeros, false),
                Arguments.of("file.bin", highEntropy, false),
                Arguments.of("noextension", highEntropy, false),
                Arguments.of("file.txt", textData, true),
                Arguments.of("file.java", textData, true),
                Arguments.of("file.xml", textData, true),
                Arguments.of("file.json", textData, true),
                Arguments.of("file.unknown", smallData, false),
                Arguments.of(null, null, false),
                Arguments.of("file.unknown", null, false),
                Arguments.of("file.unknown", new byte[] {}, false),
                Arguments.of(null, new byte[] {1, 2, 3, 4, 5}, false),
                Arguments.of("file.unk", repetitiveData, true),
                Arguments.of("file.unk", moreHighEntropy, false));
    }

    @Test
    void estimateCompressionRatioForRepetitiveData() {
        byte[] repetitive = "AAAA".repeat(1000).getBytes(StandardCharsets.UTF_8);
        double ratio = CompressionUtil.estimateCompressionRatio(repetitive);
        assertTrue(ratio < 0.5, "Repetitive data should compress well, ratio: " + ratio);
    }

    @Test
    void estimateCompressionRatioForRandomData() {
        byte[] random = new byte[1000];
        for (int i = 0; i < random.length; i++) {
            random[i] = (byte) (Math.random() * 256);
        }
        double ratio = CompressionUtil.estimateCompressionRatio(random);
        assertTrue(ratio > 0.9, "Random data should not compress well, ratio: " + ratio);
    }

    @Test
    void estimateCompressionRatioHandlesEdgeCases() {
        assertEquals(1.0, CompressionUtil.estimateCompressionRatio(null));
        assertEquals(1.0, CompressionUtil.estimateCompressionRatio(new byte[] {}));
    }

    @Test
    void textExtensionsCanBeAddedAndRemoved() {
        assertFalse(CompressionUtil.isTextExtension("file.myext"));

        CompressionUtil.addTextExtension("myext");
        assertTrue(CompressionUtil.isTextExtension("file.myext"));
        assertTrue(CompressionUtil.isTextExtension("FILE.MYEXT"));

        CompressionUtil.removeTextExtension("myext");
        assertFalse(CompressionUtil.isTextExtension("file.myext"));
    }

    @Test
    void getTextExtensionsReturnsCopy() {
        Set<String> extensions = CompressionUtil.getTextExtensions();
        assertNotNull(extensions);
        assertTrue(extensions.size() > 0);

        extensions.add("phantom");
        assertFalse(CompressionUtil.isTextExtension("file.phantom"));
    }

    @Test
    void compressedDataContainerWorks() {
        byte[] data = "test".getBytes(StandardCharsets.UTF_8);
        CompressionUtil.CompressedData cd = new CompressionUtil.CompressedData(data, true);

        assertArrayEquals(data, cd.getData());
        assertTrue(cd.isCompressed());

        CompressionUtil.CompressedData cdFalse = new CompressionUtil.CompressedData(data, false);
        assertFalse(cdFalse.isCompressed());
    }

    @Test
    void decompressTruncatedReturnsFullDataForCompleteStream() throws IOException {
        byte[] original = repeatingBytes(100_000);
        byte[] compressed = CompressionUtil.compress(original);

        assertArrayEquals(
                original,
                CompressionUtil.decompressTruncated(compressed),
                "A complete stream must decompress exactly");
    }

    @Test
    void compressedSizeIfBeneficialMatchesTheByteArrayPath() throws IOException {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("csize-parity");
        // Compressible text, incompressible random bytes, a sub-sample tiny payload, and empty
        // content: the streaming file path must report the same wire size the byte-array path
        // would send, on both the compressed and the uncompressed side of the decision.
        java.util.Random rng = new java.util.Random(7);
        byte[] random = new byte[50_000];
        rng.nextBytes(random);
        Object[][] cases = {
            {"a.txt", repeatingBytes(300_000)},
            {"b.bin", random},
            {"c.txt", repeatingBytes(100)},
            {"d.txt", new byte[0]},
        };
        for (Object[] c : cases) {
            String name = (String) c[0];
            byte[] data = (byte[]) c[1];
            java.nio.file.Path f = dir.resolve(name);
            java.nio.file.Files.write(f, data);
            CompressionUtil.CompressedData viaBytes =
                    CompressionUtil.compressIfBeneficial(name, data);
            assertEquals(
                    viaBytes.getData().length,
                    CompressionUtil.compressedSizeIfBeneficial(name, f.toFile()),
                    "wire size mismatch for "
                            + name
                            + " (compressed="
                            + viaBytes.isCompressed()
                            + ")");
        }
    }

    @Test
    void decompressTruncatedReturnsPrefixOfTruncatedStream() throws IOException {
        byte[] original = repeatingBytes(200_000);
        byte[] compressed = CompressionUtil.compress(original);
        byte[] cut = Arrays.copyOf(compressed, compressed.length / 2);

        byte[] prefix = CompressionUtil.decompressTruncated(cut);

        assertTrue(prefix.length > 0, "A mid-stream cut must still decode something");
        assertTrue(prefix.length < original.length, "The decoded output must be partial");
        assertArrayEquals(
                Arrays.copyOf(original, prefix.length),
                prefix,
                "Everything decoded before the cut must be an exact byte prefix of the original");
    }

    @Test
    void decompressTruncatedReturnsEmptyWhenHeaderIsTruncated() throws IOException {
        byte[] compressed = CompressionUtil.compress("hello".getBytes(StandardCharsets.UTF_8));
        byte[] cut = Arrays.copyOf(compressed, 4);

        assertEquals(0, CompressionUtil.decompressTruncated(cut).length);
    }

    @Test
    void decompressTruncatedRejectsNonGzipData() {
        assertThrows(
                IOException.class,
                () ->
                        CompressionUtil.decompressTruncated(
                                "not gzip".getBytes(StandardCharsets.UTF_8)),
                "Garbage input must fail, not return silently");
    }

    @Test
    void decompressTruncatedHandlesEmptyInput() throws IOException {
        assertEquals(0, CompressionUtil.decompressTruncated(new byte[0]).length);
    }

    @Test
    void decompressTruncatedRejectsOutputExceedingMaxDecompressedSize() throws IOException {
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzos = new java.util.zip.GZIPOutputStream(raw)) {
            byte[] zeros = new byte[64 * 1024];
            long remaining = CompressionUtil.MAX_DECOMPRESSED_SIZE + 1L;
            while (remaining > 0) {
                int chunk = (int) Math.min(zeros.length, remaining);
                gzos.write(zeros, 0, chunk);
                remaining -= chunk;
            }
        }
        byte[] compressed = raw.toByteArray();

        IOException fullEx =
                assertThrows(
                        IOException.class, () -> CompressionUtil.decompressTruncated(compressed));
        assertTrue(
                fullEx.getMessage()
                        .contains("exceeds limit of " + CompressionUtil.MAX_DECOMPRESSED_SIZE));

        // Even a truncated stream that expands past the limit must be rejected.
        byte[] truncated = Arrays.copyOf(compressed, compressed.length - 8);
        IOException truncatedEx =
                assertThrows(
                        IOException.class, () -> CompressionUtil.decompressTruncated(truncated));
        assertTrue(
                truncatedEx
                        .getMessage()
                        .contains("exceeds limit of " + CompressionUtil.MAX_DECOMPRESSED_SIZE));
    }

    private static byte[] repeatingBytes(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ('a' + (i % 26));
        }
        return data;
    }
}
