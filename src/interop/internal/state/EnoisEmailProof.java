package internal.state;

import java.time.LocalDate;

public record EnoisEmailProof(String id, String email, String name, LocalDate birthDate, String passwordHash,
                              long createdAt, long expiresAt, boolean used) {
    public boolean pending() { return !email.isEmpty(); }
    public boolean found() { return !id.isEmpty(); }
}
