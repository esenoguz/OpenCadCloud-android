# Native entry points are covered by proguard-android-optimize.txt.
# decoder_io.cpp and android_font_host.h call these static methods by name.
-keep class com.opencadcloud.bench.DecodeFiles {
    public static int open(java.lang.String,int);
    public static int temporary();
    public static int alter(java.lang.String,java.lang.String);
}
-keep class com.opencadcloud.bench.NativeText {
    public static java.lang.String decode(byte[],java.lang.String,boolean,java.lang.String);
    public static void registerStyle(java.lang.String,java.lang.String);
    public static double[] clip(java.lang.String);
    public static float[] outline(java.lang.String,double,java.lang.String,double);
    public static boolean hasTextOverrides();
}
# cad-core/src/bridge.rs calls the erased Kotlin callback on large drawings.
-keep interface kotlin.jvm.functions.Function1 {
    public java.lang.Object invoke(java.lang.Object);
}
