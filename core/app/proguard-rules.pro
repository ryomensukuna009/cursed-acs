-ignorewarnings

-dontwarn **
-dontnote **

# Standard R8 Release Obfuscation & Hardening
-repackageclasses 'com.tom.rv2ide.obf'
-allowaccessmodification

# Keep source filenames & line numbers for CrashBuddy stacktraces and generics/annotations metadata
-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*

# Preserve native method signatures and JNI symbol bindings
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve WebView JavascriptInterface methods for bridges
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Preserve ViewBinding & DataBinding implementations
-keep class * implements androidx.viewbinding.ViewBinding {
    public static *** inflate(...);
    public static *** bind(...);
    *;
}
-keep class * extends androidx.databinding.ViewDataBinding { *; }
-keep class androidx.databinding.** { *; }

# Preserve AndroidX, Material, Preference, and Fragment classes instantiated reflectively or via XML
-keep class * extends androidx.fragment.app.Fragment {
    public <init>(...);
}
-keep class * extends androidx.preference.PreferenceFragmentCompat {
    public <init>(...);
}
-keep class com.tom.rv2ide.fragments.** {
    public <init>(...);
}
-keep class com.termux.app.TerminalFragment { *; }
-keep class androidx.preference.** { *; }
-keep class androidx.fragment.app.** { *; }
-keep class com.google.android.material.** {
    public <init>(...);
}
-keep class androidx.appcompat.** {
    public <init>(...);
}
-keep class androidx.coordinatorlayout.widget.CoordinatorLayout$Behavior { *; }
-keep class * extends androidx.coordinatorlayout.widget.CoordinatorLayout$Behavior {
    public <init>(...);
}
-keep class * extends androidx.recyclerview.widget.RecyclerView$LayoutManager {
    public <init>(...);
}

# Preserve custom views and XML-inflated constructors
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Preserve custom preferences for XML inflation
-keep public class * extends androidx.preference.Preference {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Preserve AI Agent models, configs, quota/auth DTOs, MCP/JSON classes, and completion providers
-keep class com.tom.rv2ide.artificial.** { *; }
-keep interface com.tom.rv2ide.artificial.** { *; }
-keep enum com.tom.rv2ide.artificial.** { *; }

# Preserve LSP completion, signature, edit, and snippet models
-keep class com.tom.rv2ide.lsp.models.** { *; }
-keep class com.tom.rv2ide.lsp.edits.** { *; }
-keep class com.tom.rv2ide.lsp.api.** { *; }
-keep class com.tom.rv2ide.lsp.internal.model.** { *; }
-keep class com.tom.rv2ide.lsp.snippets.** { *; }
-keep class com.tom.rv2ide.editor.language.utils.** { *; }

# Preserve Shell and process execution
-keep class com.tom.rv2ide.shell.** { *; }
-keep class com.termux.** { *; }

# Preserve diagnostics, problems, and doctor models
-keep class com.tom.rv2ide.problems.** { *; }
-keep class com.tom.rv2ide.doctor.** { *; }

# Preserve AIDL interfaces
-keep interface * extends android.os.IInterface { *; }

-keep class javax.** { *; }
-keep class jdkx.** { *; }

# keep javac classes
-keep class openjdk.** { *; }

# Android builder model interfaces
-keep class com.android.** { *; }

# Tooling API classes
-keep class com.tom.rv2ide.tooling.** { *; }

# Builder model implementations
-keep class com.tom.rv2ide.builder.model.** { *; }

# Eclipse
-keep class org.eclipse.** { *; }

# JAXP
-keep class jaxp.** { *; }
-keep class org.w3c.** { *; }
-keep class org.xml.** { *; }

# Services
-keep @com.google.auto.service.AutoService class ** {
}
-keepclassmembers class ** {
    @com.google.auto.service.AutoService <methods>;
}

# EventBus
-keepclassmembers class ** {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
-keep enum org.greenrobot.eventbus.ThreadMode { *; }
-keepclassmembers class * extends org.greenrobot.eventbus.util.ThrowableFailureEvent {
    <init>(java.lang.Throwable);
}

# Preserve Sora Editor & Tree-Sitter JNI classes / native methods
-keep class io.github.rosemoe.sora.** { *; }
-keep interface io.github.rosemoe.sora.** { *; }
-keep class com.tom.rv2ide.projects.util.StringSearch {
    packageName(java.nio.file.Path);
}
-keep class * implements org.antlr.v4.runtime.Lexer {
    <init>(...);
}
-keep class * extends com.tom.rv2ide.lsp.java.providers.completion.IJavaCompletionProvider {
    <init>(...);
}
-keep class com.tom.rv2ide.editor.api.IEditor { *; }
-keep class * extends com.tom.rv2ide.inflater.IViewAdapter { *; }
-keep class * extends com.tom.rv2ide.inflater.drawable.IDrawableParser {
    <init>(...);
    android.graphics.drawable.Drawable parse();
    android.graphics.drawable.Drawable parseDrawable();
}
-keep class com.tom.rv2ide.utils.DialogUtils {  public <methods>; }

# APK Metadata
-keep class com.tom.rv2ide.models.ApkMetadata { *; }
-keep class com.tom.rv2ide.models.ArtifactType { *; }
-keep class com.tom.rv2ide.models.MetadataElement { *; }

# Parcelable
-keepclassmembers class * implements android.os.Parcelable {
  public static final android.os.Parcelable$Creator CREATOR;
}

# Used in preferences
-keep enum org.eclipse.lemminx.dom.builder.EmptyElements { *; }
-keep enum com.tom.rv2ide.xml.permissions.Permission { *; }

# Lots of native methods in tree-sitter
# There are some fields as well that are accessed from native field
-keepclasseswithmembers class ** {
    native <methods>;
}

-keep class com.tom.rv2ide.treesitter.** { *; }
-keep class com.itsaky.androidide.treesitter.** { *; }

# Retrofit 2
-dontwarn retrofit2.**
-keep class retrofit2.** { *; }

-keepclasseswithmembers class * {
    @retrofit2.http.* <methods>;
}

# OkHttp3 & Okio
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**
-keep class okio.** { *; }
-dontwarn okio.**

# Stat uploader
-keep class com.tom.rv2ide.stats.** { *; }

# Gson
-keep class com.google.gson.** { *; }
-keep class * extends com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer

-keepclassmembers,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}

## Retain generic signatures of TypeToken and its subclasses with R8 version 3.0 and higher.
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

# Kotlinx Serialization
-keep class kotlinx.serialization.** { *; }
-keep,includedescriptorclasses class com.tom.rv2ide.**$$serializer { *; }
-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
    *** Companion;
}

# CrashBuddy & runtime Class.forName targets
-keep class com.tom.rv2ide.crash.** { *; }
-keep class com.tom.rv2ide.models.** { *; }
-keep class com.tom.rv2ide.projects.FileManager { *; }
-keep class com.tom.rv2ide.lsp.kotlin.KotlinServerProcessManager { *; }
-keep class com.tom.rv2ide.lsp.kotlin.KotlinClasspathProvider { *; }
-keep class com.android.tools.r8.** { *; }
-keep class com.android.apksig.** { *; }
-keep class androidx.core.graphics.PathParser { *; }

## Themes
-keep enum com.tom.rv2ide.ui.themes.IDETheme {
  *;
}

## Contributor models - deserialized with GSON
-keep class * implements com.tom.rv2ide.contributors.Contributor {
  *;
}

# Suppress wissing class warnings
## These are used in annotation processing process in the Java Compiler
-dontwarn sun.reflect.annotation.AnnotationParser
-dontwarn sun.reflect.annotation.AnnotationType
-dontwarn sun.reflect.annotation.EnumConstantNotPresentExceptionProxy
-dontwarn sun.reflect.annotation.ExceptionProxy

## Used in Logback. We do not need this though.
-dontwarn jakarta.servlet.ServletContainerInitializer

## These are used in JGit
## TODO(itsaky): Verify if it is safe to ignore these warnings
-dontwarn java.lang.ProcessHandle
-dontwarn java.lang.management.ManagementFactory
-dontwarn org.ietf.jgss.GSSContext
-dontwarn org.ietf.jgss.GSSCredential
-dontwarn org.ietf.jgss.GSSException
-dontwarn org.ietf.jgss.GSSManager
-dontwarn org.ietf.jgss.GSSName
-dontwarn org.ietf.jgss.Oid

-keep class * extends java.lang.Record { *; }
-keepclassmembers class * extends java.lang.Record {
    <init>(...);
}
# Preserve LSP setup servers and installer interfaces
-keep class com.tom.rv2ide.setup.servers.** { *; }
-keep interface com.tom.rv2ide.setup.servers.ILanguageServerInstaller { *; }
-keep class openjdk.tools.javac.** { *; }

# Preserve custom UI widgets inflated in XML
-keep class com.tom.rv2ide.ui.MaxHeightNestedScrollView { *; }
-keepclassmembers class com.tom.rv2ide.ui.MaxHeightNestedScrollView {
    <init>(...);
}
