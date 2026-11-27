package internal.data_access;
import java.nio.charset.*;
import java.util.Arrays;
/** Bounded deterministic transformations over bytes supplied by the data plane. */
public final class TaskTransforms {
    private TaskTransforms(){}
    public static boolean supported(String kind){return kind.equals("text.uppercase.v1")||kind.equals("media.invert.v1")||kind.equals("media.thumbnail.png.v1");}
    public static void validatePng(byte[] input) { PngThumbnail.validate(input); }
    public static byte[] run(String kind,byte[] input){
        if(input.length>65536)throw new IllegalArgumentException("DATA_INPUT: task input exceeds 64 KiB");
        if(kind.equals("media.thumbnail.png.v1"))return PngThumbnail.render(input);
        if(kind.equals("text.uppercase.v1")) {
            try {var text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(input)).toString();
                byte[] out=text.toUpperCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                if(out.length>65536)throw new IllegalArgumentException();return out;
            }catch(Exception e){throw new IllegalArgumentException("DATA_INPUT: invalid/big UTF-8 text");}
        }
        if(!kind.equals("media.invert.v1"))throw new IllegalArgumentException("DATA_INPUT: unsupported task version");
        // Deliberately narrow PGM fixture: P5\nWIDTH HEIGHT\n255\n followed by pixels.
        int a=index(input,0),b=index(input,a+1),c=index(input,b+1);
        if(a!=2||b<4||b>32||c<0||c>40||input[0]!='P'||input[1]!='5')throw new IllegalArgumentException("DATA_INPUT: invalid PGM");
        String dimensions=new String(input,a+1,b-a-1,StandardCharsets.US_ASCII);
        String[] wh=dimensions.split(" ",-1);int w,h;
        try{if(wh.length!=2)throw new IllegalArgumentException();w=Integer.parseInt(wh[0]);h=Integer.parseInt(wh[1]);}catch(Exception e){throw new IllegalArgumentException("DATA_INPUT: invalid dimensions");}
        if(w<1||h<1||w>128||h>128||!new String(input,b+1,c-b-1,StandardCharsets.US_ASCII).equals("255")||input.length-c-1!=w*h)
            throw new IllegalArgumentException("DATA_INPUT: PGM bounds");
        byte[] result=input.clone();for(int i=c+1;i<result.length;i++)result[i]=(byte)(255-(result[i]&255));return result;
    }
    private static int index(byte[] b,int offset){if(offset<0)return -1;for(int i=offset;i<b.length&&i<64;i++)if(b[i]=='\n')return i;return -1;}
    public static boolean valid(String kind,byte[] input,byte[] output){try{return java.security.MessageDigest.isEqual(run(kind,input),output);}catch(RuntimeException e){return false;}}
}
