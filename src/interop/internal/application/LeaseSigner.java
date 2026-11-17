package internal.application;

import application.protocol.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.Base64;

/** Offline, scoped, expiring tunnel capability. Never log a token or key. */
public final class LeaseSigner {
    private final byte[] key;
    public LeaseSigner(String file) {
        try {
            Path path = Path.of(file);
            var permissions = Files.getPosixFilePermissions(path);
            if (permissions.contains(PosixFilePermission.GROUP_READ) || permissions.contains(PosixFilePermission.OTHERS_READ)
                || permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE))
                throw new IllegalArgumentException("APP001: gateway key file must be private (chmod 600)");
            key = Files.readAllBytes(path);
            if (key.length < 32 || key.length > 4096) throw new IllegalArgumentException("APP001: gateway key must contain 32–4096 bytes");
        } catch (java.io.IOException e) { throw new IllegalArgumentException("APP001: cannot read private gateway key file", e); }
    }
    private byte[] mac(byte[] payload) {
        try { var mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256")); return mac.doFinal(payload); }
        catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    public String issue(byte[] deployment, String node, String session, long ttl) {
        var d = AppCodec.deployment(deployment); long now = System.currentTimeMillis();
        var lease = TunnelLease.newBuilder().setAppId(d.getAppId()).setVersion(d.getVersion()).setRevision(d.getRevision())
            .setNodeId(node).setSessionId(session).setIssuedUnixMs(now).setExpiresUnixMs(now + ttl).build().toByteArray();
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(lease) + "." + encoder.encodeToString(mac(lease));
    }
    public TunnelLease verify(String token) {
        try {
            if (token.length() > 4096) throw new IllegalArgumentException();
            String[] parts = token.split("\\.", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            byte[] payload = Base64.getUrlDecoder().decode(parts[0]);
            if (!MessageDigest.isEqual(mac(payload), Base64.getUrlDecoder().decode(parts[1]))) throw new IllegalArgumentException();
            var lease = TunnelLease.parseFrom(payload); long now = System.currentTimeMillis();
            AppCodec.validate(lease.getAppId(), lease.getVersion());
            if (lease.getNodeId().isEmpty() || lease.getSessionId().isEmpty() || lease.getRevision().isEmpty()
                || lease.getIssuedUnixMs() > now + 5000 || lease.getExpiresUnixMs() <= now
                || lease.getExpiresUnixMs() - lease.getIssuedUnixMs() > 300000) throw new IllegalArgumentException();
            return lease;
        } catch (Exception e) { throw new IllegalArgumentException("APP003: invalid or expired tunnel credential"); }
    }
}
