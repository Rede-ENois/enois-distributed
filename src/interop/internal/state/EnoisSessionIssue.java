package internal.state;

public record EnoisSessionIssue(String accessHash, String refreshHash, long createdAt, long expiresAt,
                                long refreshExpiresAt, String ip, String device, boolean restricted) {}
