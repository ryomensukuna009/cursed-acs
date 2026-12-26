/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.editor.language.utils

import com.tom.rv2ide.editor.language.treesitter.CppEditHandler
import com.tom.rv2ide.lsp.models.CompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind
import com.tom.rv2ide.lsp.models.InsertTextFormat
import com.tom.rv2ide.lsp.models.MatchLevel
import com.tom.rv2ide.lsp.models.TextEdit
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import java.io.File

/**
 * Pro IntelliSense booster providing fast, offline-capable, context-aware completions,
 * rich snippets, auto-imports, and local buffer symbol indexing across Kotlin, Gradle KTS,
 * Java, XML, JSON, and JS/TS.
 */
object LanguageIntelliSenseBooster {

  private data class BoostCandidate(
      val label: String,
      val insertText: String,
      val badge: String,
      val detail: String,
      val typePreview: String,
      val kind: CompletionItemKind,
      val isSnippet: Boolean = false,
      val requiredImport: String? = null,
      val sortGroup: Int = 5,
  )

  private val CPP_KEYWORDS =
      listOf(
          "void",
          "int",
          "float",
          "double",
          "bool",
          "char",
          "long",
          "short",
          "unsigned",
          "signed",
          "const",
          "constexpr",
          "static",
          "inline",
          "extern",
          "virtual",
          "override",
          "final",
          "return",
          "struct",
          "class",
          "enum",
          "union",
          "typedef",
          "using",
          "namespace",
          "template",
          "typename",
          "auto",
          "nullptr",
          "true",
          "false",
          "if",
          "else",
          "for",
          "while",
          "do",
          "switch",
          "case",
          "default",
          "break",
          "continue",
          "goto",
          "sizeof",
          "alignof",
          "decltype",
          "public",
          "private",
          "protected",
          "friend",
          "operator",
          "new",
          "delete",
          "this",
          "throw",
          "try",
          "catch",
          "noexcept",
          "volatile",
          "mutable",
          "explicit",
          "size_t",
          "ssize_t",
          "uintptr_t",
          "intptr_t",
          "ptrdiff_t",
          "int8_t",
          "uint8_t",
          "int16_t",
          "uint16_t",
          "int32_t",
          "uint32_t",
          "int64_t",
          "uint64_t",
      ).map { kw ->
        BoostCandidate(
            label = kw,
            insertText = kw,
            badge = "",
            detail = "C/C++ keyword",
            typePreview = "kw",
            kind = CompletionItemKind.KEYWORD,
            isSnippet = false,
            sortGroup = 0,
        )
      }

  private val KOTLIN_KEYWORDS =
      listOf(
          "val",
          "var",
          "return",
          "if",
          "else",
          "while",
          "do",
          "break",
          "continue",
          "override",
          "private",
          "public",
          "internal",
          "protected",
          "open",
          "abstract",
          "sealed",
          "data",
          "enum",
          "interface",
          "companion",
          "inline",
          "suspend",
          "true",
          "false",
          "null",
          "this",
          "super",
          "Int",
          "Long",
          "Float",
          "Double",
          "Boolean",
          "String",
          "Unit",
          "Any",
          "Nothing",
      ).map { kw ->
        BoostCandidate(
            label = kw,
            insertText = kw,
            badge = "",
            detail = "Kotlin keyword",
            typePreview = "kw",
            kind = CompletionItemKind.KEYWORD,
            isSnippet = false,
            sortGroup = 0,
        )
      }

  private val JAVA_KEYWORDS =
      listOf(
          "void",
          "int",
          "float",
          "double",
          "boolean",
          "long",
          "short",
          "byte",
          "char",
          "return",
          "public",
          "private",
          "protected",
          "static",
          "final",
          "abstract",
          "synchronized",
          "volatile",
          "interface",
          "enum",
          "extends",
          "implements",
          "if",
          "else",
          "while",
          "do",
          "switch",
          "case",
          "default",
          "break",
          "continue",
          "new",
          "this",
          "super",
          "null",
          "true",
          "false",
          "String",
          "Object",
      ).map { kw ->
        BoostCandidate(
            label = kw,
            insertText = kw,
            badge = "",
            detail = "Java keyword",
            typePreview = "kw",
            kind = CompletionItemKind.KEYWORD,
            isSnippet = false,
            sortGroup = 0,
        )
      }

  private val JSTS_KEYWORDS =
      listOf(
          "return",
          "if",
          "else",
          "while",
          "switch",
          "case",
          "default",
          "break",
          "continue",
          "true",
          "false",
          "null",
          "undefined",
          "void",
          "typeof",
          "await",
          "async",
          "number",
          "string",
          "boolean",
          "object",
          "any",
          "unknown",
          "never",
      ).map { kw ->
        BoostCandidate(
            label = kw,
            insertText = kw,
            badge = "",
            detail = "JS/TS keyword",
            typePreview = "kw",
            kind = CompletionItemKind.KEYWORD,
            isSnippet = false,
            sortGroup = 0,
        )
      }

  private val KOTLIN_SNIPPETS = listOf(
      BoostCandidate("fun", "fun \${1:name}(\${2}): \${3:Unit} {\n    \$0\n}", "SNIP", "Kotlin function", "fun", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("suspend fun", "suspend fun \${1:name}(\${2}): \${3:Unit} {\n    \$0\n}", "SNIP", "Coroutines suspend function", "suspend", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("class", "class \${1:Name}(\${2}) {\n    \$0\n}", "SNIP", "Kotlin class", "class", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("data class", "data class \${1:Name}(\n    val \${2:id}: \${3:String}\n)", "SNIP", "Kotlin data class", "data", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("sealed interface", "sealed interface \${1:UiState} {\n    data object Loading : \${1:UiState}\n}", "SNIP", "Sealed hierarchy", "sealed", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("object", "object \${1:Singleton} {\n    \$0\n}", "SNIP", "Kotlin singleton object", "object", CompletionItemKind.SNIPPET, true, sortGroup = 3),
      BoostCandidate("when", "when (\${1:value}) {\n    \${2:case} -> \$0\n    else -> Unit\n}", "SNIP", "When branch expression", "when", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("try", "try {\n    \$1\n} catch (e: Exception) {\n    \$0\n}", "SNIP", "Try / Catch block", "try", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("for", "for (\${1:item} in \${2:items}) {\n    \$0\n}", "SNIP", "For-each loop", "loop", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("Log.d", "Log.d(\"\${1:TAG}\", \"\${2:message}\")", "SNIP", "Android debug log (auto-imports android.util.Log)", "Int", CompletionItemKind.SNIPPET, true, requiredImport = "android.util.Log", sortGroup = 1),
      BoostCandidate("Log.e", "Log.e(\"\${1:TAG}\", \"\${2:error}\", \${3:throwable})", "SNIP", "Android error log (auto-imports android.util.Log)", "Int", CompletionItemKind.SNIPPET, true, requiredImport = "android.util.Log", sortGroup = 2),
      BoostCandidate("Toast.makeText", "Toast.makeText(\${1:context}, \"\${2:Message}\", Toast.LENGTH_SHORT).show()", "SNIP", "Show Android Toast (auto-imports Toast)", "Toast", CompletionItemKind.SNIPPET, true, requiredImport = "android.widget.Toast", sortGroup = 2),
      BoostCandidate("withContext", "withContext(Dispatchers.\${1|IO,Default,Main|}) {\n    \$0\n}", "SNIP", "Switch coroutine dispatcher (auto-imports)", "T", CompletionItemKind.SNIPPET, true, requiredImport = "kotlinx.coroutines.withContext", sortGroup = 2),
      BoostCandidate("LaunchedEffect", "LaunchedEffect(\${1:Unit}) {\n    \$0\n}", "SNIP", "Compose side-effect (auto-imports)", "@Composable", CompletionItemKind.SNIPPET, true, requiredImport = "androidx.compose.runtime.LaunchedEffect", sortGroup = 3),
      BoostCandidate("remember", "val \${1:state} = remember { mutableStateOf(\${2:false}) }", "SNIP", "Compose remembered state", "State<T>", CompletionItemKind.SNIPPET, true, requiredImport = "androidx.compose.runtime.remember", sortGroup = 3),
      BoostCandidate("println", "println(\"\${1:msg}\")", "FN", "Print line to stdout", "Unit", CompletionItemKind.FUNCTION, true, sortGroup = 3),
      BoostCandidate("Dispatchers.IO", "Dispatchers.IO", "P", "Coroutines IO dispatcher (auto-imports)", "CoroutineDispatcher", CompletionItemKind.PROPERTY, false, requiredImport = "kotlinx.coroutines.Dispatchers", sortGroup = 3),
      BoostCandidate("Dispatchers.Main", "Dispatchers.Main", "P", "Coroutines Main dispatcher (auto-imports)", "MainCoroutineDispatcher", CompletionItemKind.PROPERTY, false, requiredImport = "kotlinx.coroutines.Dispatchers", sortGroup = 3),
  )

  private val KOTLIN_DOUBLE_COLON = listOf(
      BoostCandidate("::class.java", "::class.java", "K", "Java Class reflection reference", "Class<T>", CompletionItemKind.PROPERTY, sortGroup = 1),
      BoostCandidate("::class", "::class", "K", "Kotlin KClass reflection reference", "KClass<T>", CompletionItemKind.PROPERTY, sortGroup = 1),
      BoostCandidate("::class.simpleName", "::class.simpleName", "P", "Simple class name string", "String?", CompletionItemKind.PROPERTY, sortGroup = 2),
  )

  private val GRADLE_KTS_ITEMS = listOf(
      BoostCandidate("plugins", "plugins {\n    alias(libs.plugins.\${1:android.application})\n}", "KTS", "Gradle plugins block", "block", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("android", "android {\n    namespace = \"\${1:com.example.app}\"\n    compileSdk = \${2:35}\n    \$0\n}", "KTS", "Android extension block", "block", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("namespace", "namespace = \"\${1:com.example.app}\"", "KTS", "Android package namespace", "String", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("compileSdk", "compileSdk = \${1:35}", "KTS", "Target compile SDK level", "Int", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("defaultConfig", "defaultConfig {\n    applicationId = \"\${1:com.example.app}\"\n    minSdk = \${2:24}\n    targetSdk = \${3:35}\n    versionCode = 1\n    versionName = \"1.0\"\n}", "KTS", "Android defaultConfig block", "block", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("minSdk", "minSdk = \${1:24}", "KTS", "Minimum Android API level", "Int", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("targetSdk", "targetSdk = \${1:35}", "KTS", "Target Android API level", "Int", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("buildTypes", "buildTypes {\n    release {\n        isMinifyEnabled = \${1:false}\n    }\n}", "KTS", "Android buildTypes block", "block", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("compileOptions", "compileOptions {\n    sourceCompatibility = JavaVersion.VERSION_17\n    targetCompatibility = JavaVersion.VERSION_17\n}", "KTS", "Java compatibility options", "block", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("kotlinOptions", "kotlinOptions {\n    jvmTarget = \"\${1:17}\"\n}", "KTS", "Kotlin compiler JVM target", "block", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("buildFeatures", "buildFeatures {\n    viewBinding = true\n}", "KTS", "Toggle AGP build features", "block", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("dependencies", "dependencies {\n    \$0\n}", "KTS", "Module dependencies block", "block", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("implementation", "implementation(\"\${1:group:artifact:version}\")", "KTS", "Implementation dependency", "Dependency?", CompletionItemKind.FUNCTION, true, sortGroup = 1),
      BoostCandidate("api", "api(\"\${1:group:artifact:version}\")", "KTS", "Transitive API dependency", "Dependency?", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("ksp", "ksp(\"\${1:group:artifact:version}\")", "KTS", "KSP symbol processor dependency", "Dependency?", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("testImplementation", "testImplementation(\"\${1:junit:junit:4.13.2}\")", "KTS", "Unit test dependency", "Dependency?", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("androidTestImplementation", "androidTestImplementation(\"\${1:androidx.test.ext:junit:1.2.1}\")", "KTS", "Instrumented test dependency", "Dependency?", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("project", "implementation(project(\":\${1:module}\"))", "KTS", "Local module project dependency", "ProjectDependency", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("google()", "google()", "KTS", "Google Maven repository", "MavenRepo", CompletionItemKind.FUNCTION, false, sortGroup = 3),
      BoostCandidate("mavenCentral()", "mavenCentral()", "KTS", "Maven Central repository", "MavenRepo", CompletionItemKind.FUNCTION, false, sortGroup = 3),
  )

  private val JAVA_SNIPPETS = listOf(
      BoostCandidate("main", "public static void main(String[] args) {\n    \$0\n}", "SNIP", "Java main entrypoint", "void", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("psvm", "public static void main(String[] args) {\n    \$0\n}", "SNIP", "Java main entrypoint", "void", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("class", "public class \${1:Name} {\n    \$0\n}", "SNIP", "Public Java class", "class", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("try", "try {\n    \$1\n} catch (Exception e) {\n    \$0\n}", "SNIP", "Try / Catch block", "try", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("for", "for (int \${1:i} = 0; \${1:i} < \${2:count}; \${1:i}++) {\n    \$0\n}", "SNIP", "Indexed for loop", "loop", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("foreach", "for (\${1:var} \${2:item} : \${3:items}) {\n    \$0\n}", "SNIP", "Enhanced for-each loop", "loop", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("Log.d", "Log.d(\"\${1:TAG}\", \"\${2:message}\");", "SNIP", "Android debug log (auto-imports android.util.Log)", "int", CompletionItemKind.SNIPPET, true, requiredImport = "android.util.Log", sortGroup = 1),
      BoostCandidate("Toast", "Toast.makeText(\${1:context}, \"\${2:Message}\", Toast.LENGTH_SHORT).show();", "SNIP", "Show Android Toast (auto-imports Toast)", "Toast", CompletionItemKind.SNIPPET, true, requiredImport = "android.widget.Toast", sortGroup = 2),
      BoostCandidate("@Override", "@Override\npublic \${1:void} \${2:method}() {\n    \$0\n}", "SNIP", "Override method annotation", "anno", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("System.out.println", "System.out.println(\"\${1:msg}\");", "FN", "Standard output print line", "void", CompletionItemKind.FUNCTION, true, sortGroup = 3),
  )

  private val XML_LAYOUT_TAGS = listOf(
      BoostCandidate("<LinearLayout", "<LinearLayout\n    android:layout_width=\"\${1:match_parent}\"\n    android:layout_height=\"\${2:wrap_content}\"\n    android:orientation=\"\${3|vertical,horizontal|}\">\n    \$0\n</LinearLayout>", "XML", "Android LinearLayout container", "ViewGroup", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<ConstraintLayout", "<androidx.constraintlayout.widget.ConstraintLayout\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"match_parent\">\n    \$0\n</androidx.constraintlayout.widget.ConstraintLayout>", "XML", "AndroidX ConstraintLayout", "ViewGroup", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<FrameLayout", "<FrameLayout\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"match_parent\">\n    \$0\n</FrameLayout>", "XML", "Android FrameLayout container", "ViewGroup", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<RecyclerView", "<androidx.recyclerview.widget.RecyclerView\n    android:id=\"@+id/\${1:recyclerView}\"\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"match_parent\" />", "XML", "AndroidX RecyclerView list", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<MaterialCardView", "<com.google.android.material.card.MaterialCardView\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"wrap_content\"\n    app:cardCornerRadius=\"12dp\">\n    \$0\n</com.google.android.material.card.MaterialCardView>", "XML", "Material 3 Card container", "CardView", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<TextView", "<TextView\n    android:id=\"@+id/\${1:titleText}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\"\n    android:text=\"\${2:Text}\" />", "XML", "Android TextView label", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<EditText", "<EditText\n    android:id=\"@+id/\${1:input}\"\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"wrap_content\"\n    android:hint=\"\${2:Enter text}\" />", "XML", "Editable text input field", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<MaterialButton", "<com.google.android.material.button.MaterialButton\n    android:id=\"@+id/\${1:button}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\"\n    android:text=\"\${2:Action}\" />", "XML", "Material 3 Button", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<Button", "<Button\n    android:id=\"@+id/\${1:button}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\"\n    android:text=\"\${2:Button}\" />", "XML", "Standard Button", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<ImageView", "<ImageView\n    android:id=\"@+id/\${1:image}\"\n    android:layout_width=\"\${2:24dp}\"\n    android:layout_height=\"\${3:24dp}\"\n    android:src=\"@drawable/\${4:ic_launcher}\" />", "XML", "Image drawable view", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<ProgressBar", "<ProgressBar\n    android:id=\"@+id/\${1:progress}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\" />", "XML", "Progress indicator", "Widget", CompletionItemKind.SNIPPET, true, sortGroup = 3),
  )

  private val XML_MANIFEST_TAGS = listOf(
      BoostCandidate("<uses-permission", "<uses-permission android:name=\"android.permission.\${1|INTERNET,READ_EXTERNAL_STORAGE,WRITE_EXTERNAL_STORAGE,CAMERA|}\" />", "XML", "Declare Android manifest permission", "Manifest", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<activity", "<activity\n    android:name=\"\${1:.MainActivity}\"\n    android:exported=\"\${2|true,false|}\" />", "XML", "Declare Android Activity", "Manifest", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("<service", "<service\n    android:name=\"\${1:.MyService}\"\n    android:exported=\"false\" />", "XML", "Declare Android Service", "Manifest", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("<intent-filter", "<intent-filter>\n    <action android:name=\"android.intent.action.MAIN\" />\n    <category android:name=\"android.intent.category.LAUNCHER\" />\n</intent-filter>", "XML", "Activity/Receiver intent filter", "Manifest", CompletionItemKind.SNIPPET, true, sortGroup = 2),
  )

  private val XML_ATTRIBUTES = listOf(
      BoostCandidate("android:layout_width", "android:layout_width=\"\${1|match_parent,wrap_content,0dp|}\"", "XML", "View width", "dimension", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("android:layout_height", "android:layout_height=\"\${1|wrap_content,match_parent,0dp|}\"", "XML", "View height", "dimension", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("android:id", "android:id=\"@+id/\${1:viewId}\"", "XML", "Unique View identifier", "id", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("android:orientation", "android:orientation=\"\${1|vertical,horizontal|}\"", "XML", "LinearLayout orientation", "enum", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:padding", "android:padding=\"\${1:12dp}\"", "XML", "Inner padding", "dimension", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:layout_margin", "android:layout_margin=\"\${1:8dp}\"", "XML", "Outer margin", "dimension", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:text", "android:text=\"\${1:Text}\"", "XML", "Text label or @string/...", "string", CompletionItemKind.PROPERTY, true, sortGroup = 1),
      BoostCandidate("android:textColor", "android:textColor=\"\${1:#FFFFFF}\"", "XML", "Text color", "color", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:textSize", "android:textSize=\"\${1:14sp}\"", "XML", "Text size in sp", "dimension", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:background", "android:background=\"\${1:#13161D}\"", "XML", "Background color or drawable", "color|ref", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:visibility", "android:visibility=\"\${1|visible,invisible,gone|}\"", "XML", "View visibility state", "enum", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:gravity", "android:gravity=\"\${1|center,center_vertical,start,end|}\"", "XML", "Content alignment inside view", "flags", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("android:src", "android:src=\"@drawable/\${1:icon}\"", "XML", "ImageView source drawable", "drawable", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("app:layout_constraintTop_toTopOf", "app:layout_constraintTop_toTopOf=\"\${1:parent}\"", "XML", "ConstraintLayout top anchor", "id|parent", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("app:layout_constraintStart_toStartOf", "app:layout_constraintStart_toStartOf=\"\${1:parent}\"", "XML", "ConstraintLayout start anchor", "id|parent", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("app:layout_constraintEnd_toEndOf", "app:layout_constraintEnd_toEndOf=\"\${1:parent}\"", "XML", "ConstraintLayout end anchor", "id|parent", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("app:layout_constraintBottom_toBottomOf", "app:layout_constraintBottom_toBottomOf=\"\${1:parent}\"", "XML", "ConstraintLayout bottom anchor", "id|parent", CompletionItemKind.PROPERTY, true, sortGroup = 2),
      BoostCandidate("tools:text", "tools:text=\"\${1:Preview}\"", "XML", "Design-time preview text", "string", CompletionItemKind.PROPERTY, true, sortGroup = 3),
  )

  private val XML_AT_VALUES = listOf(
      BoostCandidate("@+id/", "@+id/\${1:viewId}", "XML", "Create and assign new resource ID", "id", CompletionItemKind.VALUE, true, sortGroup = 1),
      BoostCandidate("@id/", "@id/\${1:viewId}", "XML", "Reference existing resource ID", "id", CompletionItemKind.VALUE, true, sortGroup = 1),
      BoostCandidate("@string/", "@string/\${1:app_name}", "XML", "Reference string resource", "string", CompletionItemKind.VALUE, true, sortGroup = 1),
      BoostCandidate("@drawable/", "@drawable/\${1:icon}", "XML", "Reference drawable resource", "drawable", CompletionItemKind.VALUE, true, sortGroup = 1),
      BoostCandidate("@color/", "@color/\${1:colorPrimary}", "XML", "Reference color resource", "color", CompletionItemKind.VALUE, true, sortGroup = 1),
      BoostCandidate("@dimen/", "@dimen/\${1:spacing}", "XML", "Reference dimen resource", "dimen", CompletionItemKind.VALUE, true, sortGroup = 2),
      BoostCandidate("@style/", "@style/\${1:Theme}", "XML", "Reference style resource", "style", CompletionItemKind.VALUE, true, sortGroup = 2),
  )

  private val JSON_BASE_ITEMS = listOf(
      BoostCandidate("true", "true", "JSON", "Boolean true literal", "boolean", CompletionItemKind.KEYWORD, false, sortGroup = 1),
      BoostCandidate("false", "false", "JSON", "Boolean false literal", "boolean", CompletionItemKind.KEYWORD, false, sortGroup = 1),
      BoostCandidate("null", "null", "JSON", "Null value literal", "null", CompletionItemKind.KEYWORD, false, sortGroup = 1),
      BoostCandidate("\"key\": \"value\"", "\"\${1:key}\": \"\${2:value}\"", "SNIP", "JSON string property", "property", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("\"object\": {}", "\"\${1:key}\": {\n    \$0\n}", "SNIP", "JSON object block", "object", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("\"array\": []", "\"\${1:items}\": [\n    \$0\n]", "SNIP", "JSON array block", "array", CompletionItemKind.SNIPPET, true, sortGroup = 2),
  )

  private val PACKAGE_JSON_KEYS = listOf(
      "name", "version", "description", "main", "module", "type", "scripts",
      "dependencies", "devDependencies", "peerDependencies", "license", "author", "repository"
  )

  private val TSCONFIG_JSON_KEYS = listOf(
      "compilerOptions", "target", "module", "strict", "esModuleInterop", "skipLibCheck",
      "moduleResolution", "outDir", "rootDir", "include", "exclude", "paths", "baseUrl"
  )

  private val GOOGLE_SERVICES_KEYS = listOf(
      "project_info", "project_number", "project_id", "storage_bucket",
      "client", "client_info", "mobilesdk_app_id", "android_client_info", "package_name", "api_key"
  )

  private val JSTS_ITEMS = listOf(
      BoostCandidate("function", "function \${1:name}(\${2:params}) {\n    \$0\n}", "SNIP", "JS function declaration", "function", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("async function", "async function \${1:name}(\${2:params}) {\n    \$0\n}", "SNIP", "Async function returning Promise", "async", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("const", "const \${1:name} = \${2:value};", "K", "Block-scoped constant", "const", CompletionItemKind.KEYWORD, true, sortGroup = 1),
      BoostCandidate("let", "let \${1:name} = \${2:value};", "K", "Mutable block-scoped variable", "let", CompletionItemKind.KEYWORD, true, sortGroup = 2),
      BoostCandidate("interface", "interface \${1:Name} {\n    \${2:prop}: \${3:string};\n}", "TS", "TypeScript interface declaration", "interface", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("type", "type \${1:Alias} = \${2:string};", "TS", "TypeScript type alias", "type", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("class", "class \${1:Name} {\n    constructor(\${2}) {\n        \$0\n    }\n}", "JS", "ES6 class template", "class", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("import", "import { \${1:symbol} } from '\${2:module}';", "JS", "ES module named import", "module", CompletionItemKind.SNIPPET, true, sortGroup = 1),
      BoostCandidate("export default", "export default \${1:symbol};", "JS", "Default module export", "export", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("try", "try {\n    \$1\n} catch (err) {\n    console.error(err);\n}", "SNIP", "Try / Catch error handling", "try", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("console.log", "console.log(\"\${1:msg}\");", "JS", "Log to stdout / DevTools", "void", CompletionItemKind.FUNCTION, true, sortGroup = 1),
      BoostCandidate("console.error", "console.error(\"\${1:err}\");", "JS", "Log error message", "void", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("fetch", "const res = await fetch(\"\${1:https://api.example.com}\");\nconst data = await res.json();", "JS", "Fetch API async HTTP request", "Promise<Response>", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("Promise.all", "await Promise.all([\${1}])", "JS", "Await concurrent promises", "Promise<T[]>", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("JSON.parse", "JSON.parse(\${1:jsonString})", "JS", "Parse JSON string into object", "any", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("JSON.stringify", "JSON.stringify(\${1:obj}, null, 2)", "JS", "Serialize object to JSON string", "string", CompletionItemKind.FUNCTION, true, sortGroup = 2),
      BoostCandidate("setTimeout", "setTimeout(() => {\n    \$0\n}, \${1:500});", "JS", "Delayed timer callback", "number", CompletionItemKind.SNIPPET, true, sortGroup = 3),
      BoostCandidate("document.querySelector", "document.querySelector(\"\${1:selector}\")", "JS", "Query first matching DOM element", "Element | null", CompletionItemKind.FUNCTION, true, sortGroup = 3),
      // Mobile / Frida JS scripting conveniences
      BoostCandidate("Java.perform", "Java.perform(() => {\n    \$0\n});", "HOOK", "Frida Android Java runtime hook", "void", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("Interceptor.attach", "Interceptor.attach(\${1:addr}, {\n    onEnter(args) {\n        \$0\n    },\n    onLeave(retval) {\n    }\n});", "HOOK", "Frida native hook Interceptor", "InvocationListener", CompletionItemKind.SNIPPET, true, sortGroup = 2),
      BoostCandidate("Module.findExportByName", "Module.findExportByName(\"\${1:libc.so}\", \"\${2:symbol}\")", "HOOK", "Locate exported native function address", "NativePointer | null", CompletionItemKind.FUNCTION, true, sortGroup = 3),
  )

  fun completeKotlin(
      content: ContentReference,
      position: CharPosition,
      filePath: String?,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()

    if (lineToCursor.endsWith("::") || lineToCursor.substringAfterLast(' ').contains("::")) {
      val afterColon = lineToCursor.substringAfterLast("::")
      val q = "::$afterColon"
      return toItems(KOTLIN_DOUBLE_COLON, q, content, isJava = false)
    }

    val prefix = extractIdentPrefix(lineToCursor)
    if (prefix.isEmpty() && !lineToCursor.endsWith(".")) return emptyList()

    val isKts = filePath?.endsWith(".gradle.kts", ignoreCase = true) == true
    val candidates = ArrayList<BoostCandidate>()
    if (isKts) {
      candidates.addAll(GRADLE_KTS_ITEMS)
    } else if (!lineToCursor.endsWith(".")) {
      candidates.addAll(KOTLIN_KEYWORDS)
      candidates.addAll(KOTLIN_SNIPPETS)
    }
    if (prefix.isNotEmpty()) {
      collectBufferSymbols(content, isJava = false, prefix = prefix, out = candidates)
    }
    return toItems(candidates, prefix, content, isJava = false)
  }

  fun completeJava(
      content: ContentReference,
      position: CharPosition,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val prefix = extractIdentPrefix(lineToCursor)
    if (prefix.isEmpty()) return emptyList()

    val candidates = ArrayList<BoostCandidate>()
    if (!lineToCursor.endsWith(".")) {
      candidates.addAll(JAVA_KEYWORDS)
      candidates.addAll(JAVA_SNIPPETS)
    }
    collectBufferSymbols(content, isJava = true, prefix = prefix, out = candidates)
    return toItems(candidates, prefix, content, isJava = true)
  }

  fun completeXml(
      content: ContentReference,
      position: CharPosition,
      filePath: String?,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val trimmed = lineToCursor.trimStart()

    val isManifest = filePath?.let { File(it).name.equals("AndroidManifest.xml", ignoreCase = true) } == true
    val atIdx = lineToCursor.lastIndexOf('@')
    val ltIdx = lineToCursor.lastIndexOf('<')
    val quoteCount = lineToCursor.count { it == '"' }
    val insideQuotes = quoteCount % 2 == 1

    val candidates = ArrayList<BoostCandidate>()
    val query: String

    if (atIdx >= 0 && insideQuotes && atIdx > lineToCursor.lastIndexOf('"')) {
      query = lineToCursor.substring(atIdx)
      candidates.addAll(XML_AT_VALUES)
    } else if (insideQuotes) {
      val valAfterQuote = lineToCursor.substringAfterLast('"')
      query = valAfterQuote
      for (v in listOf("match_parent", "wrap_content", "parent", "vertical", "horizontal", "visible", "invisible", "gone", "center")) {
        candidates.add(BoostCandidate(v, v, "XML", "Android XML value", "value", CompletionItemKind.VALUE, sortGroup = 2))
      }
    } else if (ltIdx >= 0 && !lineToCursor.substring(ltIdx).contains(' ') && !lineToCursor.substring(ltIdx).contains('>')) {
      query = lineToCursor.substring(ltIdx)
      candidates.addAll(if (isManifest) XML_MANIFEST_TAGS else XML_LAYOUT_TAGS)
    } else {
      query = lineToCursor.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == ':' }
      if (query.isEmpty() && !trimmed.startsWith("<") && !lineToCursor.endsWith(":")) return emptyList()
      candidates.addAll(XML_ATTRIBUTES)
    }

    return toItems(candidates, query, content, isJava = false)
  }

  fun completeJson(
      content: ContentReference,
      position: CharPosition,
      filePath: String?,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val rawToken = lineToCursor.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '"' || it == '-' }
    val prefix = rawToken.removePrefix("\"")
    if (prefix.isEmpty() && !rawToken.endsWith("\"")) return emptyList()

    val fileName = filePath?.let { File(it).name.lowercase() }.orEmpty()
    val candidates = ArrayList<BoostCandidate>()
    candidates.addAll(JSON_BASE_ITEMS)

    val schemaKeys =
        when (fileName) {
          "package.json" -> PACKAGE_JSON_KEYS
          "tsconfig.json" -> TSCONFIG_JSON_KEYS
          "google-services.json" -> GOOGLE_SERVICES_KEYS
          else -> emptyList()
        }
    for (k in schemaKeys) {
      candidates.add(
          BoostCandidate(
              label = "\"$k\"",
              insertText = "\"$k\": \"\${1:value}\"",
              badge = "JSON",
              detail = "$fileName property",
              typePreview = "property",
              kind = CompletionItemKind.PROPERTY,
              isSnippet = true,
              sortGroup = 1,
          )
      )
    }
    return toItems(candidates, rawToken, content, isJava = false)
  }

  fun completeJsTs(
      content: ContentReference,
      position: CharPosition,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val prefix = extractIdentPrefix(lineToCursor)
    if (prefix.isEmpty() && !lineToCursor.endsWith(".")) return emptyList()

    val candidates = ArrayList<BoostCandidate>(JSTS_ITEMS.size + JSTS_KEYWORDS.size)
    if (!lineToCursor.endsWith(".")) {
      candidates.addAll(JSTS_KEYWORDS)
    }
    candidates.addAll(JSTS_ITEMS)
    if (prefix.isNotEmpty()) {
      collectBufferSymbols(content, isJava = false, prefix = prefix, out = candidates, isJsTs = true)
    }
    return toItems(candidates, prefix, content, isJava = false)
  }

  fun completeCpp(
      content: ContentReference,
      position: CharPosition,
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val prefix = extractIdentPrefix(lineToCursor)
    if (prefix.isEmpty()) return emptyList()

    val beforePrefix = lineToCursor.dropLast(prefix.length)
    if (beforePrefix.endsWith(".") ||
        beforePrefix.endsWith("->") ||
        beforePrefix.endsWith("::") ||
        lineToCursor.trimStart().startsWith("#")) {
      return emptyList()
    }

    return toItems(CPP_KEYWORDS, prefix, content, isJava = false)
  }

  private fun extractIdentPrefix(lineToCursor: String): String {
    var i = lineToCursor.length
    while (i > 0) {
      val c = lineToCursor[i - 1]
      if (c.isLetterOrDigit() || c == '_' || c == '$') {
        i--
      } else {
        break
      }
    }
    return lineToCursor.substring(i)
  }

  private fun collectBufferSymbols(
      content: ContentReference,
      isJava: Boolean,
      prefix: String,
      out: MutableList<BoostCandidate>,
      isJsTs: Boolean = false,
  ) {
    val ref = content.reference ?: return
    val maxLines = minOf(ref.lineCount, 1200)
    val seen = HashSet<String>(64)

    val fnRegex =
        if (isJsTs) Regex("""(?:async\s+)?function\s+([A-Za-z_$][A-Za-z0-9_$]*)""")
        else if (isJava) Regex("""(?:public|private|protected|static|final|\s)+[\w<>\[\]]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        else Regex("""fun\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_?.]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

    val varRegex =
        if (isJsTs) Regex("""(?:const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)""")
        else if (isJava) Regex("""\b(?:final\s+)?[A-Z][A-Za-z0-9_<>]*\s+([a-z_][A-Za-z0-9_]*)\s*[=;]""")
        else Regex("""\b(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)""")

    val classRegex = Regex("""\b(?:class|interface|object|enum|type)\s+([A-Za-z_$][A-Za-z0-9_$]*)""")

    for (lineIdx in 0 until maxLines) {
      val line = ref.getLineString(lineIdx)
      if (line.length > 240) continue

      classRegex.find(line)?.let { m ->
        val name = m.groupValues[1]
        if (name.length >= 2 && seen.add(name) && CompletionItem.matchLevel(name, prefix) != MatchLevel.NO_MATCH) {
          out.add(BoostCandidate(name, name, "C", "Defined in current file (line ${lineIdx + 1})", "class", CompletionItemKind.CLASS, sortGroup = 4))
        }
      }
      fnRegex.find(line)?.let { m ->
        val name = m.groupValues[1]
        if (name !in setOf("if", "for", "while", "switch", "catch") && name.length >= 2 && seen.add(name) && CompletionItem.matchLevel(name, prefix) != MatchLevel.NO_MATCH) {
          out.add(BoostCandidate(name, "$name()", "F", "Declared at line ${lineIdx + 1}", "local fn", CompletionItemKind.FUNCTION, sortGroup = 4))
        }
      }
      varRegex.find(line)?.let { m ->
        val name = m.groupValues[1]
        if (name.length >= 2 && seen.add(name) && CompletionItem.matchLevel(name, prefix) != MatchLevel.NO_MATCH) {
          out.add(BoostCandidate(name, name, "V", "Local variable (line ${lineIdx + 1})", "local", CompletionItemKind.VARIABLE, sortGroup = 4))
        }
      }
      if (out.size > 48) break
    }
  }

  private fun toItems(
      candidates: List<BoostCandidate>,
      query: String,
      content: ContentReference,
      isJava: Boolean,
  ): List<CompletionItem> {
    val cleanQuery = query.trim()
    val result = ArrayList<CompletionItem>()
    val seen = HashSet<String>()

    val filterQuery =
        if (cleanQuery.isEmpty() || cleanQuery == "<" || cleanQuery == "\"" || cleanQuery == "::") {
          ""
        } else {
          cleanQuery
        }

    for (c in candidates) {
      if (!seen.add(c.label)) continue
      val match =
          if (filterQuery.isEmpty()) {
            MatchLevel.CASE_INSENSITIVE_PREFIX
          } else {
            val direct = CompletionItem.matchLevel(c.label, cleanQuery)
            if (direct != MatchLevel.NO_MATCH) {
              direct
            } else {
              val stripped = c.label.removePrefix("<").removePrefix("\"")
              val strippedQuery = cleanQuery.removePrefix("<").removePrefix("\"")
              if (strippedQuery.isNotEmpty()) CompletionItem.matchLevel(stripped, strippedQuery) else MatchLevel.NO_MATCH
            }
          }
      if (match == MatchLevel.NO_MATCH) continue

      val autoImportEdits = c.requiredImport?.let { buildImportTextEditIfNeeded(content, it, isJava) }
      val item = CompletionItem().apply {
        ideLabel = c.label
        detail = if (c.badge.isNotEmpty()) "[${c.badge}] ${c.detail}" else c.detail
        overrideTypeText = c.typePreview
        insertText = c.insertText
        ideSortText = "8_${c.sortGroup}_${c.label}"
        insertTextFormat = if (c.isSnippet) InsertTextFormat.SNIPPET else InsertTextFormat.PLAIN_TEXT
        completionKind = c.kind
        matchLevel = match
        additionalTextEdits = autoImportEdits
        editHandler = CppEditHandler(c.label, c.insertText)
      }
      result.add(item)
    }

    return if (filterQuery.isEmpty()) result else CompletionItem.filterAndRank(result, filterQuery)
  }

  private fun buildImportTextEditIfNeeded(
      content: ContentReference,
      fqcn: String,
      isJava: Boolean,
  ): List<TextEdit>? {
    val ref = content.reference ?: return null
    val scanLines = minOf(ref.lineCount, 90)
    var packageLine = -1
    var lastImportLine = -1

    for (i in 0 until scanLines) {
      val trimmed = ref.getLineString(i).trim()
      if (trimmed.startsWith("package ")) {
        packageLine = i
      } else if (trimmed.startsWith("import ")) {
        if (trimmed.contains(fqcn)) {
          return null
        }
        lastImportLine = i
      }
    }

    val insertLine =
        when {
          lastImportLine >= 0 -> lastImportLine + 1
          packageLine >= 0 -> packageLine + 1
          else -> 0
        }
    val importStatement = if (isJava) "import $fqcn;\n" else "import $fqcn\n"
    val prefixNewline = if (lastImportLine < 0 && packageLine >= 0) "\n" else ""
    val pos = Position(insertLine, 0)
    return listOf(TextEdit(Range(pos, pos), "$prefixNewline$importStatement"))
  }
}
