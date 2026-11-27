package internal.state;

/** The existing session and profile columns read in a single SQL snapshot. */
public record EnoisSessionRow(
        boolean found, long expiresAtMillis, long refreshExpiresAtMillis, boolean revoked, boolean sanctionsOnly, String sanction,
        String id, String username, String name, String headline, String email,
        boolean emailVerified, boolean totp, boolean emailOtp, boolean federatedSecondFactor,
        boolean hasPassword, boolean onboardingCompleted) {
    public static EnoisSessionRow missing() {
        return new EnoisSessionRow(false, 0, 0, false, false, "", "", "", "", null, "",
                false, false, false, false, false, false);
    }
}
