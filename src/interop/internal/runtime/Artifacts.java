package internal.runtime;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
public final class Artifacts {
    private Artifacts(){}
    public static String digest() {
        try {
            String home=System.getProperty("enois.home");
            if(home==null)return sha256("isolated-test-bundle".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return sha256((sha256(Files.readAllBytes(Path.of(home,"lib","enois-worker.jar")))
                +sha256(Files.readAllBytes(Path.of(home,"lib","common.jar")))) .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }catch(java.io.IOException e){throw new IllegalStateException("ARTIFACT_STATE: cannot verify installed worker bundle",e);}
    }
    public static String sha256(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IllegalStateException(e);}}
    public static boolean validDigest(String value){return value.matches("[a-f0-9]{64}");}
    public static void verify(String expected){if(!digest().equals(expected))throw new IllegalArgumentException("ARTIFACT_INPUT: installed worker bundle differs from assignment");}
}
