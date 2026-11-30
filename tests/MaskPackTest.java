package dev.denver.dressroomadvanced;
import java.io.*;
import java.util.zip.*;
final class MaskPackTest {
    static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
    public static void main(String[] args)throws Exception {
        File file=new File(args[0]);
        try(VideoMaskPack p=new VideoMaskPack(file)) {
            check(p.timeline.count()==1814,"frames");check(p.unique==1,"dedup");
            check(p.width==576&&p.height==576,"geometry");check(p.maskAt(0)==0,"start");
            check(p.maskAt(60466)==0,"last ms");check(p.maskAt(60467)==-1,"end");
            check(p.maskAt(-1)==-1,"negative");check(p.png(0).length>33,"valid PNG");
            check(p.sha256.equals(VideoMaskPack.hash(new File(args[1]))),"media identity");
            try{p.png(1);throw new AssertionError("accepted invalid mask index");}catch(IOException expected){}
        }
        File bad=File.createTempFile("invalid-mask", ".zip");
        try {
            try(ZipOutputStream z=new ZipOutputStream(new FileOutputStream(bad))){z.putNextEntry(new ZipEntry("manifest.properties"));z.write("schema=99\n".getBytes());z.closeEntry();}
            try(VideoMaskPack ignored=new VideoMaskPack(bad)){throw new AssertionError("accepted invalid schema");}catch(IOException expected){}
        }finally{bad.delete();}
        System.out.println("Mask pack checks passed");
    }
}
