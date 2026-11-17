package internal.application;

import application.protocol.*;
import runtime.protocol.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.Base64;

/** Crypto/encoding boundary; control and data services decide who receives grants. */
public final class LeaseSigner {
    private final byte[] key;
    public LeaseSigner(String file) {
        try {
            Path path=Path.of(file);var p=Files.getPosixFilePermissions(path);
            if(p.contains(PosixFilePermission.GROUP_READ)||p.contains(PosixFilePermission.OTHERS_READ)||p.contains(PosixFilePermission.GROUP_WRITE)||p.contains(PosixFilePermission.OTHERS_WRITE))
                throw new IllegalArgumentException("APP001: signing key file must be private (chmod 600)");
            key=Files.readAllBytes(path);
            if(key.length<32||key.length>4096)throw new IllegalArgumentException("APP001: signing key must contain 32–4096 bytes");
        }catch(java.io.IOException e){throw new IllegalArgumentException("APP001: cannot read private signing key",e);}
    }
    private byte[] mac(byte[] payload){try{var m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(payload);}catch(Exception e){throw new IllegalStateException(e);}}
    private String sign(byte[] payload){var e=Base64.getUrlEncoder().withoutPadding();return e.encodeToString(payload)+"."+e.encodeToString(mac(payload));}
    private byte[] verified(String token){
        if(token.length()>8192)throw new IllegalArgumentException();var parts=token.split("\\.",-1);
        if(parts.length!=2)throw new IllegalArgumentException();byte[] payload=Base64.getUrlDecoder().decode(parts[0]);
        if(!MessageDigest.isEqual(mac(payload),Base64.getUrlDecoder().decode(parts[1])))throw new IllegalArgumentException();return payload;
    }
    private static void time(long issued,long expiry){long now=System.currentTimeMillis();if(issued>now+5000||expiry<=now||expiry<=issued||expiry-issued>300000)throw new IllegalArgumentException();}
    // Independent protocol fixtures use the same current profile, never legacy role-less tokens.
    public String issue(byte[] bytes,String node,String session,long ttl){var d=AppCodec.deployment(bytes);long now=System.currentTimeMillis();return sign(TunnelLease.newBuilder()
        .setAppId(d.getAppId()).setVersion(d.getVersion()).setRevision(d.getRevision()).setNodeId(node).setSessionId(session)
        .setIssuedUnixMs(now).setExpiresUnixMs(now+ttl).setAudience("gateway").setRole("backend-replica").setTrusted(true)
        .setControllerEpoch(1).setGrantGeneration(1).setDeploymentGeneration(Math.max(1,d.getGeneration())).setSessionGeneration(now).build().toByteArray());}
    public String backend(Deployment d,NodeGrant g,String session,long sessionGeneration,long epoch,long expiry){long now=System.currentTimeMillis();return sign(TunnelLease.newBuilder()
        .setAppId(d.getAppId()).setVersion(d.getVersion()).setRevision(d.getRevision()).setNodeId(g.getNodeId()).setSessionId(session)
        .setIssuedUnixMs(now).setExpiresUnixMs(expiry).setAudience("gateway").setRole("backend-replica").setTrusted(g.getTrusted())
        .setControllerEpoch(epoch).setGrantGeneration(g.getGeneration()).setDeploymentGeneration(d.getGeneration()).setSessionGeneration(sessionGeneration).build().toByteArray());}
    public String access(NodeGrant g,String session,long sessionGeneration,long epoch,long expiry,String audience){long now=System.currentTimeMillis();return sign(AccessLease.newBuilder()
        .setAudience(audience).setNodeId(g.getNodeId()).setSessionId(session).setAppId(g.getAppId()).addAllRoles(g.getRolesList()).addAllCapabilities(g.getCapabilitiesList())
        .setSlots(g.getSlots()).setTrusted(g.getTrusted()).setDraining(g.getDraining()).setControllerEpoch(epoch).setGrantGeneration(g.getGeneration())
        .setSessionGeneration(sessionGeneration).setIssuedUnixMs(now).setExpiresUnixMs(expiry).build().toByteArray());}
    public TunnelLease verify(String token){try{var l=TunnelLease.parseFrom(verified(token));time(l.getIssuedUnixMs(),l.getExpiresUnixMs());AppCodec.validate(l.getAppId(),l.getVersion());
        if(!l.getAudience().equals("gateway")||!l.getRole().equals("backend-replica")||!l.getTrusted()||l.getNodeId().isEmpty()||l.getSessionId().isEmpty()||l.getRevision().isEmpty()
            ||l.getControllerEpoch()<1||l.getGrantGeneration()<1||l.getDeploymentGeneration()<1||l.getSessionGeneration()<1)throw new IllegalArgumentException();return l;
        }catch(Exception e){throw new IllegalArgumentException("APP003: invalid or expired gateway credential");}}
    public AccessLease verifyAccess(String token){try{var l=AccessLease.parseFrom(verified(token));time(l.getIssuedUnixMs(),l.getExpiresUnixMs());AppCodec.validate(l.getAppId(),"1");
        if(!(l.getAudience().equals("data")||l.getAudience().equals("tasks"))||!l.getTrusted()||l.getNodeId().isEmpty()||l.getSessionId().isEmpty()
            ||l.getControllerEpoch()<1||l.getGrantGeneration()<1||l.getSessionGeneration()<1||l.getSlots()<1||l.getSlots()>16)throw new IllegalArgumentException();return l;
        }catch(Exception e){throw new IllegalArgumentException("DATA_AUTH: invalid or expired data credential");}}
}
