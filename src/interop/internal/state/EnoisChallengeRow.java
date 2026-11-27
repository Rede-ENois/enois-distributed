package internal.state;

public record EnoisChallengeRow(String id, String userId, String method, String codeHash,
                                int attempts, long expiresAtMillis, boolean consumed) {
    static EnoisChallengeRow missing() {
        return new EnoisChallengeRow("", "", "", "", 0, 0, false);
    }
}
