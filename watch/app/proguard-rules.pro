# 10.2.1：R8 体积压缩规则（仅 release 生效，debug 包不压缩）
#
# 原则：本应用自己的代码一行不改行为——类名、方法名、字段名、实现全部原样保留；
#      只让 R8 裁剪/压缩 AndroidX、Kotlin 等第三方依赖库以及未使用的资源。

# 1) 本应用所有类与成员完整保留（不裁剪、不混淆、不重写）
-keep class com.watchpcremote.** { *; }

# 2) 保留调试定位与反射需要的信息（崩溃日志仍带行号、类名）
-keepattributes SourceFile,LineNumberTable,InnerClasses,EnclosingMethod,Signature,Exceptions,Annotation,*Annotation*

# 3) Manifest 中声明的四大组件（AGP 会自动生成，这里显式兜底）
-keep class * extends android.app.Activity
-keep class * extends android.app.Application
-keep class * extends android.app.Service
-keep class * extends android.content.BroadcastReceiver
-keep class * extends android.content.ContentProvider

# 4) 布局资源里用到的自定义 View（当前没有，留作以后新增时不被裁剪）
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# 5) 依赖库通过反射/序列化访问的常见入口（AndroidX 自带 consumer 规则，这里只做低风险兜底）
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
