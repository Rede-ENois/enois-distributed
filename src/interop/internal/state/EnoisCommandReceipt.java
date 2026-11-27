package internal.state;

public record EnoisCommandReceipt(String hash, String status, int code, String body) {}
