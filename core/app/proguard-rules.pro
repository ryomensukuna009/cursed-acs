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
-keepclassmembers class com.tom.rv2ide.artificial.** {
    *** Companion;
}

# Preserve Toolchain analyzer, compatibility matrix, package manager, auto-fix & lifecycle orchestration
-keep class com.tom.rv2ide.toolchain.** { *; }
-keep interface com.tom.rv2ide.toolchain.** { *; }
-keep enum com.tom.rv2ide.toolchain.** { *; }
-keepclassmembers class com.tom.rv2ide.toolchain.** {
    *** Companion;
}
-keep class com.tom.rv2ide.lifecycle.** { *; }

# Preserve v4.2.0-v5.0.0 build log, path sanitizer, palette & official build info utilities
-keep class com.tom.rv2ide.utils.BuildLogErrorExtractor { *; }
-keep class com.tom.rv2ide.utils.BuildLogErrorExtractor$** { *; }
-keep class com.tom.rv2ide.utils.ProjectPathSanitizer { *; }
-keep class com.tom.rv2ide.utils.ProjectPathSanitizer$** { *; }
-keep class com.tom.rv2ide.utils.FileTypeColorPalette { *; }
-keep class com.tom.rv2ide.utils.FileTypeColorPalette$** { *; }
-keep class com.tom.rv2ide.utils.BuildInfoUtils { *; }
-keep class com.tom.rv2ide.utils.BuildInfoUtils$** { *; }

# Preserve fast regex syntax language, completion window, and virtualized large-file viewer
-keep class com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage { *; }
-keep class com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage$** { *; }
-keep class com.tom.rv2ide.editor.ui.EditorCompletionWindow { *; }
-keep class com.tom.rv2ide.editor.ui.EditorCompletionWindow$** { *; }
-keep class com.tom.rv2ide.ui.VirtualizedLargeFileView { *; }
-keep class com.tom.rv2ide.ui.VirtualizedLargeFileView$** { *; }

# Preserve LSP completion, signature, edit, and snippet models
-keep class com.tom.rv2ide.lsp.** { *; }
-keep interface com.tom.rv2ide.lsp.** { *; }
-keep enum com.tom.rv2ide.lsp.** { *; }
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

# Tooling API & Project manager interfaces / model proxies
-keep class com.tom.rv2ide.tooling.** { *; }
-keep interface com.tom.rv2ide.tooling.** { *; }
-keep enum com.tom.rv2ide.tooling.** { *; }
-keep class com.tom.rv2ide.projects.** { *; }
-keep interface com.tom.rv2ide.projects.** { *; }
-keep enum com.tom.rv2ide.projects.** { *; }

# Builder model implementations
-keep class com.tom.rv2ide.builder.model.** { *; }

# Eclipse & LSP4J / JSON-RPC interfaces & models
-keep class org.eclipse.** { *; }
-keep class org.eclipse.lsp4j.** { *; }
-keep interface org.eclipse.lsp4j.** { *; }
-keep enum org.eclipse.lsp4j.** { *; }

# JAXP
-keep class jaxp.** { *; }
-keep class org.w3c.** { *; }
-keep class org.xml.** { *; }

# Services & ServiceLoader SPI types (prevent R8 from repackaging SPI names into com.tom.rv2ide.obf.* e.g. *.bc)
-keep @com.google.auto.service.AutoService class ** {
    <init>(...);
}
-keepclassmembers class ** {
    @com.google.auto.service.AutoService <methods>;
}
-keep class com.tom.rv2ide.actions.ActionsRegistry { *; }
-keep class com.tom.rv2ide.actions.internal.DefaultActionsRegistry { *; }
-keep class com.tom.rv2ide.app.configuration.** { *; }
-keep class com.tom.rv2ide.indexing.IIndexService { *; }
-keep class com.tom.rv2ide.lookup.Lookup { *; }
-keep class com.tom.rv2ide.lookup.internal.DefaultLookup { *; }
-keep class com.tom.rv2ide.templates.ITemplateProvider { *; }
-keep class com.tom.rv2ide.templates.ITemplateWidgetViewProvider { *; }
-keep class com.tom.rv2ide.templates.impl.** { *; }
-keep class com.tom.rv2ide.ui.themes.IThemeManager { *; }
-keep class com.tom.rv2ide.ui.themes.ThemeManager { *; }
-keep class com.tom.rv2ide.xml.resources.ResourceTableRegistry { *; }
-keep class com.tom.rv2ide.xml.versions.ApiVersionsRegistry { *; }
-keep class com.tom.rv2ide.xml.widgets.WidgetTableRegistry { *; }
-keep class ch.qos.logback.classic.spi.Configurator { *; }
-keep class com.tom.rv2ide.logging.IDELoggingConfigurator { *; }
-keep class io.ktor.client.HttpClientEngineContainer { *; }
-keep class io.ktor.serialization.kotlinx.KotlinxSerializationExtensionProvider { *; }
-keep class kotlin.reflect.jvm.internal.impl.builtins.BuiltInsLoader { *; }
-keep class kotlin.reflect.jvm.internal.impl.resolve.ExternalOverridabilityCondition { *; }
-keep class kotlinx.coroutines.CoroutineExceptionHandler { *; }
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class org.jetbrains.kotlin.builtins.BuiltInsLoader { *; }
-keep class org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor { *; }
-keep class org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar { *; }
-keep class org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar { *; }
-keep class org.jetbrains.kotlin.resolve.ExternalOverridabilityCondition { *; }
-keep class org.jetbrains.kotlin.resolve.jvm.jvmSignature.KotlinToJvmSignatureMapper { *; }
-keep class org.jetbrains.kotlin.util.ModuleVisibilityHelper { *; }
-keep class org.slf4j.spi.SLF4JServiceProvider { *; }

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

# Kotlinx Serialization & Kotlin Metadata
-keep class kotlin.Metadata { *; }
-keep class kotlinx.serialization.** { *; }
-keep,includedescriptorclasses class **$$serializer { *; }
-keep,includedescriptorclasses class com.tom.rv2ide.**$$serializer { *; }
-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
    *** Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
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

# Suppress verified optional desktop / JDK / JPMS / JMX / Android-hidden-API transitive warnings
## Hidden Android framework Binder AIDL interfaces used by SilentInstaller
-dontwarn android.content.IIntentSender
-dontwarn android.content.IIntentSender$Stub
-dontwarn android.content.pm.IPackageInstaller
-dontwarn android.content.pm.IPackageInstaller$Stub
-dontwarn android.content.pm.IPackageInstallerSession
-dontwarn android.content.pm.IPackageInstallerSession$Stub
-dontwarn android.content.pm.IPackageManager
-dontwarn android.content.pm.IPackageManager$Stub
-dontwarn android.os.IUserManager
-dontwarn android.os.IUserManager$Stub

## Desktop JDK / AWT / ImageIO / JMX / StAX / JPMS / annotation-processing classes in R8, Android tools, JNA, JGit & OpenJDK javac/jdeps
-dontwarn com.sun.management.HotSpotDiagnosticMXBean
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn java.lang.Runtime$Version
-dontwarn java.lang.module.**
-dontwarn java.util.spi.ToolProvider
-dontwarn javax.lang.model.**
-dontwarn javax.management.**
-dontwarn javax.tools.**
-dontwarn javax.xml.stream.**
-dontwarn jdk.internal.misc.VM

## Older Kotlin stdlib Cloneable default impl referenced by sora-editor
-dontwarn kotlin.Cloneable$DefaultImpls

## Compile-time annotation & desktop Swing classes referenced by embedded Kotlin compiler / IntelliJ AST classes
-dontwarn javax.swing.Icon
-dontwarn kotlin.annotations.jvm.Mutable
-dontwarn kotlin.annotations.jvm.ReadOnly
-dontwarn org.jetbrains.annotations.ApiStatus$Obsolete
-dontwarn org.jetbrains.kotlin.com.google.errorprone.annotations.**
-dontwarn org.jetbrains.kotlin.com.google.j2objc.annotations.**

## Used in annotation processing process in the Java Compiler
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
