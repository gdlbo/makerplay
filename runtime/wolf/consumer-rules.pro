# JNI entry points for librpgm / wolf_native.
-keep class io.github.gdlbo.makerplay.runtime.wolf.WolfNativeJni {
    <methods>;
}
-keep class io.github.gdlbo.makerplay.runtime.wolf.WolfArchiveNative {
    <methods>;
}
# SDL binds its JNI natives by name through RegisterNatives at runtime.
-keep class org.libsdl.app.** {
    <methods>;
}
