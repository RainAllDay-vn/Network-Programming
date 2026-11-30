package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Atomic CSV-backed user repository ({@code <storageDir>/db/users.csv}) with in-memory indexes.
 */
public final class UserStore {

    private static final List<String> HEADER = List.of(
            "userId", "username", "fullName", "saltHex", "passwordHashHex", "createdAt");
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_.-]{3,32}$");
    private static final int MIN_PASSWORD_LENGTH = 4;
    private static final int MAX_FULLNAME_LENGTH = 100;

    private final Path usersCsvPath;
    private final Object lock = new Object();
    private final Map<Long, UserRecord> byId = new HashMap<>();
    private final Map<String, UserRecord> byNormalizedUsername = new HashMap<>();
    private long nextUserId = 1L;

    public UserStore(Path storageRoot) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        Path dbDir = storageRoot.resolve("db");
        Files.createDirectories(dbDir);
        this.usersCsvPath = dbDir.resolve("users.csv");
        loadFromDisk();
    }

    public UserRecord register(String rawUsername, String rawPassword, String rawFullName)
            throws UserStoreException {
        String username = rawUsername == null ? "" : rawUsername.trim();
        String fullName = rawFullName == null ? "" : rawFullName.trim();

        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new UserStoreException(
                    "BAD_REQUEST",
                    "Username must be 3-32 characters using letters, digits, '_', '.', or '-'.");
        }
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new UserStoreException(
                    "BAD_REQUEST",
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        if (fullName.isEmpty() || fullName.length() > MAX_FULLNAME_LENGTH) {
            throw new UserStoreException(
                    "BAD_REQUEST",
                    "fullName must be 1-" + MAX_FULLNAME_LENGTH + " characters.");
        }

        String normalized = normalizeUsername(username);
        String saltHex = PasswordHasher.generateSaltHex();
        String hashHex = PasswordHasher.hashPasswordHex(rawPassword, saltHex);

        synchronized (lock) {
            if (byNormalizedUsername.containsKey(normalized)) {
                throw new UserStoreException("USERNAME_TAKEN", "Username already taken: " + username);
            }

            long assignedId = nextUserId++;
            UserRecord record = new UserRecord(
                    assignedId,
                    username,
                    fullName,
                    saltHex,
                    hashHex,
                    System.currentTimeMillis());

            byId.put(assignedId, record);
            byNormalizedUsername.put(normalized, record);
            try {
                persistLocked();
            } catch (IOException e) {
                byId.remove(assignedId);
                byNormalizedUsername.remove(normalized);
                nextUserId--;
                throw new UserStoreException("INTERNAL_ERROR", "Failed to persist user account: " + e.getMessage());
            }
            return record;
        }
    }

    public Optional<UserRecord> authenticate(String rawUsername, String rawPassword) {
        if (rawUsername == null || rawUsername.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            return Optional.empty();
        }
        String normalized = normalizeUsername(rawUsername.trim());
        final UserRecord record;
        synchronized (lock) {
            record = byNormalizedUsername.get(normalized);
        }
        if (record == null) {
            return Optional.empty();
        }
        if (!PasswordHasher.verify(rawPassword, record.saltHex(), record.passwordHashHex())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    public UserRecord updateFullName(long userId, String rawFullName) throws UserStoreException {
        String fullName = rawFullName == null ? "" : rawFullName.trim();
        if (fullName.isEmpty() || fullName.length() > MAX_FULLNAME_LENGTH) {
            throw new UserStoreException(
                    "BAD_REQUEST", "fullName must be 1-" + MAX_FULLNAME_LENGTH + " characters.");
        }
        synchronized (lock) {
            UserRecord old = require(userId);
            return replaceLocked(old, new UserRecord(
                    userId, old.username(), fullName, old.saltHex(), old.passwordHashHex(), old.createdAt()));
        }
    }

    public void changePassword(long userId, String oldPassword, String newPassword) throws UserStoreException {
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new UserStoreException(
                    "BAD_REQUEST", "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        synchronized (lock) {
            UserRecord old = require(userId);
            if (!PasswordHasher.verify(oldPassword, old.saltHex(), old.passwordHashHex())) {
                throw new UserStoreException("INVALID_CREDENTIALS", "Old password is wrong.");
            }
            String saltHex = PasswordHasher.generateSaltHex();
            replaceLocked(old, new UserRecord(userId, old.username(), old.fullName(), saltHex,
                    PasswordHasher.hashPasswordHex(newPassword, saltHex), old.createdAt()));
        }
    }

    private UserRecord require(long userId) throws UserStoreException {
        UserRecord record = byId.get(userId);
        if (record == null) {
            throw new UserStoreException("INTERNAL_ERROR", "Account does not exist.");
        }
        return record;
    }

    private UserRecord replaceLocked(UserRecord old, UserRecord updated) throws UserStoreException {
        index(updated);
        try {
            persistLocked();
        } catch (IOException e) {
            index(old);
            throw new UserStoreException("INTERNAL_ERROR", "Failed to persist user account.");
        }
        return updated;
    }

    private void index(UserRecord record) {
        byId.put(record.userId(), record);
        byNormalizedUsername.put(normalizeUsername(record.username()), record);
    }

    public Optional<UserRecord> findById(long userId) {
        synchronized (lock) {
            return Optional.ofNullable(byId.get(userId));
        }
    }

    public Optional<UserRecord> findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            return Optional.ofNullable(byNormalizedUsername.get(normalizeUsername(username.trim())));
        }
    }

    public int count() {
        synchronized (lock) {
            return byId.size();
        }
    }

    public Path csvPath() {
        return usersCsvPath;
    }

    private void loadFromDisk() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(usersCsvPath);
        if (rows.isEmpty()) {
            return;
        }

        int startIdx = 0;
        if (HEADER.equals(rows.get(0))) {
            startIdx = 1;
        }

        synchronized (lock) {
            long maxId = 0L;
            for (int i = startIdx; i < rows.size(); i++) {
                List<String> row = rows.get(i);
                if (row.size() != HEADER.size()) {
                    throw new IOException(
                            "Corrupted users.csv row " + (i + 1) + ": expected "
                                    + HEADER.size() + " columns, got " + row.size());
                }
                long userId = Long.parseLong(row.get(0));
                String username = row.get(1);
                String fullName = row.get(2);
                String saltHex = row.get(3);
                String hashHex = row.get(4);
                long createdAt = Long.parseLong(row.get(5));

                UserRecord record = new UserRecord(userId, username, fullName, saltHex, hashHex, createdAt);
                byId.put(userId, record);
                byNormalizedUsername.put(normalizeUsername(username), record);
                if (userId > maxId) {
                    maxId = userId;
                }
            }
            nextUserId = maxId + 1L;
        }
    }

    private void persistLocked() throws IOException {
        List<UserRecord> ordered = new ArrayList<>(byId.values());
        ordered.sort(Comparator.comparingLong(UserRecord::userId));

        List<List<String>> rows = new ArrayList<>(ordered.size());
        for (UserRecord u : ordered) {
            rows.add(List.of(
                    Long.toString(u.userId()),
                    u.username(),
                    u.fullName(),
                    u.saltHex(),
                    u.passwordHashHex(),
                    Long.toString(u.createdAt())));
        }
        CsvCodec.writeTableAtomically(usersCsvPath, HEADER, rows);
    }

    private static String normalizeUsername(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    public static final class UserStoreException extends Exception {
        private final String errorCode;

        public UserStoreException(String errorCode, String message) {
            super(message);
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
