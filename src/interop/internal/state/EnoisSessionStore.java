package internal.state;

public interface EnoisSessionStore {
    EnoisSessionRow readEnoisSession(String storedToken);
    EnoisLogoutRow logout(String scope, String key, String requestHash, String token, String refreshToken);

    static boolean supports(StateStore store) {
        return store instanceof EnoisSessionStore;
    }

    static EnoisSessionStore from(StateStore store) {
        return (EnoisSessionStore) store;
    }
}
