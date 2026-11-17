package internal.data_access;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
public final class PrivateText {
    private PrivateText(){}
    public static String read(String file){try{var p=Path.of(file);var mode=Files.getPosixFilePermissions(p);
        if(mode.contains(PosixFilePermission.GROUP_READ)||mode.contains(PosixFilePermission.OTHERS_READ)||mode.contains(PosixFilePermission.GROUP_WRITE)||mode.contains(PosixFilePermission.OTHERS_WRITE))throw new IllegalArgumentException();
        String text=Files.readString(p).trim();if(text.length()<32||text.length()>1024||text.chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException();return text;
    }catch(Exception e){throw new IllegalArgumentException("DATA_INPUT: operator token must be a private file containing 32–1024 characters",e);}}
}
