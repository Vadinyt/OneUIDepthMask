package dev.denver.dressroomadvanced;
import java.util.Arrays;
public final class VideoAutoGeometryTest {
    static void eq(int[] expected,int[] actual){if(!Arrays.equals(expected,actual))throw new AssertionError(Arrays.toString(actual));}
    public static void main(String[] args) {
        eq(new int[]{155,0,421,576},VideoAutoGeometryMath.crop(576,576,1080,2340,290,0,789,2340));
        eq(new int[]{0,0,1080,2340},VideoAutoGeometryMath.crop(1080,2340,1080,2340,0,0,1080,2340));
        eq(null,VideoAutoGeometryMath.crop(576,576,1080,2340,0,0,499,2340));
        eq(null,VideoAutoGeometryMath.crop(576,576,1080,2340,0,0,1080,2340));
        eq(null,VideoAutoGeometryMath.crop(576,576,1080,2340,-1,0,789,2340));
        eq(null,VideoAutoGeometryMath.crop(0,576,1080,2340,290,0,789,2340));
        System.out.println("PASS: verified square crop, exact aspect, invalid geometry and off-center rejection");
    }
}
