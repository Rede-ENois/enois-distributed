package internal.state;

/** The logout outcome stored in the existing idempotency table. */
public record EnoisLogoutRow(String requestHash, String state, int status, String body) {}
