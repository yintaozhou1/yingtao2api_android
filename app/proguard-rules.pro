-keep class io.github.neoruaa.glasmio.glass.LiquidMenuNativeField { *; }

# WebView JS bridges (e.g. Raccoon 滑块验证的 AndroidBridge)
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# 底栏选中透镜跟手：MainActivity 通过公开对象引用调用 NavigationTabMotion 的原生 JVM 方法。
# 保留类名与指定方法/字段，避免 R8 混淆后反射匹配失败导致 release 版透镜无法跟手。
-keep class io.github.neoruaa.glasmio.ui.NavigationTabMotion {
    public <init>(...);
    public void press();
    public void release();
    public void moveTo(float, float, boolean);
    public float getCenterPx();
    public float getWidthPx();
    private boolean isTopBar;
    private float targetCenter;
}

# pointerInput(vararg keys) 对应的修饰符节点中保留了 keys 数组（内含 selectionMotion 引用）。
# 仅保留该类的字段与 Modifier.Node 父类的 child 字段即可，不全局保留所有 Modifier.Node 子类。
-keep class androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNodeImpl {
    java.lang.Object key1;
    java.lang.Object[] keys;
}
-keepclassmembers class androidx.compose.ui.Modifier$Node {
    androidx.compose.ui.Modifier$Node child;
}
-keep class androidx.compose.ui.node.NodeChain {
    public androidx.compose.ui.Modifier$Node getHead$ui();
}

-keep class androidx.compose.ui.platform.AndroidComposeView {
    public androidx.compose.ui.node.LayoutNode getRoot();
}
-keep class androidx.compose.ui.node.LayoutNode {
    public androidx.compose.ui.node.NodeChain getNodes$ui();
    public java.util.List getChildren$ui();
}
