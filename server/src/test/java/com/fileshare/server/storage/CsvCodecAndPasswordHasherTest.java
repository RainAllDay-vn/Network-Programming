package com.fileshare.server.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvCodecAndPasswordHasherTest {

    @Test
    void formatRowAndParseHandleCommasQuotesNewlinesAndNulls() {
        List<String> fields = Arrays.asList(
                "plain",
                "with, comma",
                "say \"hello\"",
                "line1\nline2",
                "win\r\nnewline",
                null,
                "");

        String formatted = CsvCodec.formatRow(fields);
        assertEquals(
                "plain,\"with, comma\",\"say \"\"hello\"\"\",\"line1\nline2\",\"win\r\nnewline\",,",
                formatted);

        List<List<String>> parsed = CsvCodec.parse(formatted + "\n");
        assertEquals(1, parsed.size());
        assertEquals(
                List.of("plain", "with, comma", "say \"hello\"", "line1\nline2", "win\r\nnewline", "", ""),
                parsed.get(0));
    }

    @Test
    void parseHandlesEmptyContentAndRejectsUnterminatedQuotes() {
        assertTrue(CsvCodec.parse("").isEmpty());
        assertTrue(CsvCodec.parse(null).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> CsvCodec.parse("a,\"unterminated"));
    }

    @Test
    void writeTableAtomicallyAndReadTableRoundTrip(@TempDir Path tempDir) throws IOException {
        Path csvPath = tempDir.resolve("db").resolve("sample.csv");
        assertTrue(CsvCodec.readTable(csvPath).isEmpty());

        List<String> header = List.of("id", "name", "notes");
        List<List<String>> rows = List.of(
                Arrays.asList("1", "Alice, Jr.", "Line A\nLine B"),
                Arrays.asList("2", "Bob \"The Builder\"", null));

        CsvCodec.writeTableAtomically(csvPath, header, rows);

        assertTrue(Files.exists(csvPath));
        assertFalse(Files.exists(csvPath.resolveSibling("sample.csv.tmp")));

        List<List<String>> readBack = CsvCodec.readTable(csvPath);
        assertEquals(3, readBack.size());
        assertEquals(header, readBack.get(0));
        assertEquals(List.of("1", "Alice, Jr.", "Line A\nLine B"), readBack.get(1));
        assertEquals(List.of("2", "Bob \"The Builder\"", ""), readBack.get(2));

        List<List<String>> updatedRows = List.of(List.of("3", "Charlie", "updated"));
        CsvCodec.writeTableAtomically(csvPath, header, updatedRows);
        List<List<String>> overwritten = CsvCodec.readTable(csvPath);
        assertEquals(2, overwritten.size());
        assertEquals(List.of("3", "Charlie", "updated"), overwritten.get(1));
    }

    @Test
    void passwordHasherGeneratesSaltsAndVerifiesHashes() {
        String salt1 = PasswordHasher.generateSaltHex();
        String salt2 = PasswordHasher.generateSaltHex();

        assertEquals(32, salt1.length());
        assertTrue(salt1.matches("^[0-9a-f]{32}$"));
        assertNotEquals(salt1, salt2);

        String hash1 = PasswordHasher.hashPasswordHex("s3cret-pass!", salt1);
        String hash2 = PasswordHasher.hashPasswordHex("s3cret-pass!", salt1);
        String hashDiffSalt = PasswordHasher.hashPasswordHex("s3cret-pass!", salt2);

        assertEquals(64, hash1.length());
        assertTrue(hash1.matches("^[0-9a-f]{64}$"));
        assertEquals(hash1, hash2);
        assertNotEquals(hash1, hashDiffSalt);

        assertTrue(PasswordHasher.verify("s3cret-pass!", salt1, hash1));
        assertFalse(PasswordHasher.verify("wrong-pass", salt1, hash1));

        char tamperedChar = hash1.charAt(0) == 'a' ? 'b' : 'a';
        String tamperedHash = tamperedChar + hash1.substring(1);
        assertFalse(PasswordHasher.verify("s3cret-pass!", salt1, tamperedHash));

        assertFalse(PasswordHasher.verify("s3cret-pass!", salt1, "not-hex"));
        assertFalse(PasswordHasher.verify(null, salt1, hash1));
        assertFalse(PasswordHasher.verify("s3cret-pass!", null, hash1));
        assertFalse(PasswordHasher.verify("s3cret-pass!", salt1, null));
    }
}
