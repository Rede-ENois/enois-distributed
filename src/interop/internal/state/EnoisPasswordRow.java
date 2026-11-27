package internal.state;

public record EnoisPasswordRow(String userId, String hash, boolean resetNeeded, boolean pending) {}
