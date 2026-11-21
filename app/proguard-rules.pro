# 精确保留 AndroidManifest.xml 中声明的 Application / Activity / Service / BroadcastReceiver 入口组件，
# 允许 R8 对内部安全状态机、加密协议与策略实现类执行正常的压缩与符号混淆（VULN-14）。
-keep public class com.tjz.padguard.PadGuardApp {
    public <init>();
}
-keep public class com.tjz.padguard.ui.KidsLauncherActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.ParentDashboardActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.FaceAuthActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.UsageReportActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.BlockOverlayActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.EmergencyRecoveryActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.GuardModeGuideActivity {
    public <init>();
}
-keep public class com.tjz.padguard.ui.ScanWebLoginQrActivity {
    public <init>();
}
-keep public class com.tjz.padguard.service.UsageMonitorService {
    public <init>();
}
-keep public class com.tjz.padguard.service.GuardAccessibilityService {
    public <init>();
}
-keep public class com.tjz.padguard.service.MediaControlNotificationListener {
    public <init>();
}
-keep public class com.tjz.padguard.admin.GuardDeviceAdminReceiver {
    public <init>();
}
-keep public class com.tjz.padguard.receiver.BootAndScreenReceiver {
    public <init>();
}
-keep public class com.tjz.padguard.updater.SilentInstallResultReceiver {
    public <init>();
}
-keep public class com.tjz.padguard.receiver.CrashRecoveryReceiver {
    public <init>();
}

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
