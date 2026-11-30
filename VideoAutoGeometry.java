package dev.denver.dressroomadvanced;
import android.graphics.Rect;
final class VideoAutoGeometry {
    static boolean supportedDevice() {
        return "SM-S916B".equals(android.os.Build.MODEL)
                && android.os.Build.VERSION.SDK_INT==37
                && android.os.Build.VERSION.INCREMENTAL.endsWith("S916BXXUAGZIF");
    }
    static Rect crop(int w,int h,int dw,int dh,Rect surface) {
        if(surface==null)return null;
        int[] r=VideoAutoGeometryMath.crop(w,h,dw,dh,surface.left,surface.top,surface.right,surface.bottom);
        return r==null?null:new Rect(r[0],r[1],r[2],r[3]);
    }
}
