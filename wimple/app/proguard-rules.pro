# Wimple ProGuard / R8 optimization rules

# Keep all Fragment classes and public constructors for FragmentManager & PreferenceHeaderFragmentCompat
-keep public class * extends androidx.fragment.app.Fragment {
    public <init>();
    public <init>(...);
}
-keep class kr.blogspot.charlie0301.wimple.**Fragment { *; }

# Keep AndroidX Preference classes for XML inflation
-keep public class * extends androidx.preference.Preference {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
    public <init>(android.content.Context);
}
-keep public class * extends androidx.preference.PreferenceFragmentCompat {
    public <init>();
    public <init>(...);
}

# Keep all Activities in Wimple
-keep public class * extends androidx.appcompat.app.AppCompatActivity {
    public <init>();
}
-keep class kr.blogspot.charlie0301.wimple.**Activity { *; }

# Custom UI widgets referenced in layouts
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public void set*(...);
}
-keep class kr.blogspot.charlie0301.wimple.widget.** { *; }

# WebView & JavascriptInterface for Whooing Web Authentication
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class kr.blogspot.charlie0301.wimple.SplashScreenActivity$WebAppInterface { *; }
-keepclassmembers class kr.blogspot.charlie0301.wimple.SplashScreenActivity$WebAppInterface {
    public *;
}

# MPAndroidChart uses reflection for animation and renderers
-keep class com.github.mikephil.charting.** { *; }
-dontwarn com.github.mikephil.charting.**

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
