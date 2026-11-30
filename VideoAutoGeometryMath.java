package dev.denver.dressroomadvanced;
/** Tested normalized, centered Samsung crop. Fail closed for unsupported geometry. */
final class VideoAutoGeometryMath {
    static int[] crop(int w,int h,int dw,int dh,int l,int t,int r,int b) {
        if(w<=0||h<=0||dw<=0||dh<=0||l<0||t<0||r>dw||b>dh||l>=r||t>=b)return null;
        double ratio=(double)dw/dh/((double)w/h);
        double fx=Math.min(1,ratio),fy=Math.min(1,1/ratio);
        if(Math.abs((r-l)/(double)dw-fx)>0.025||Math.abs((b-t)/(double)dh-fy)>0.025
            ||Math.abs((long)l+r-dw)>dw*0.025||Math.abs((long)t+b-dh)>dh*0.025)return null;
        int x=(int)Math.round(l*(double)w/dw),y=(int)Math.round(t*(double)h/dh);
        int right=(int)Math.round(r*(double)w/dw),bottom=(int)Math.round(b*(double)h/dh);
        if(x>=right||y>=bottom)return null;
        return new int[]{x,y,right,bottom};
    }
}
