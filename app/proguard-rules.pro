# Shizuku instantiates this binder by name in a separate process.
-keep class cn.bijia.app.display.MallDisplayService { public <init>(android.content.Context); }
-keep class cn.bijia.app.display.MallDisplayMain { public static void main(java.lang.String[]); }
# Conscrypt's pre-KitKat / KitKat socket adapters reference old platform
# internals. Neither adapter is selected on our Android 11+ runtime.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl
