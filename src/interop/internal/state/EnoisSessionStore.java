package internal.state;

public interface EnoisSessionStore {
    EnoisSessionRow readEnoisSession(String storedToken);
    EnoisSessionRow readEnoisRefresh(String storedRefresh);
    boolean revokeEnoisRefresh(String storedRefresh, EnoisSessionRow prior, long now);
    boolean rotateEnoisRefresh(String storedRefresh, EnoisSessionRow prior, String accessHash,
                               String refreshHash, long now, long expiresAt, long refreshExpiresAt);
    EnoisLogoutRow logout(String scope, String key, String requestHash, String token, String refreshToken);
    EnoisSecondFactorStore secondFactor();
    EnoisLoginStore login();
    EnoisEmailVerificationStore emailVerification();
    EnoisSignupStore signup();

    static boolean supports(StateStore store) {
        return store instanceof EnoisSessionStore;
    }

    static EnoisSessionStore from(StateStore store) {
        return (EnoisSessionStore) store;
    }
}
