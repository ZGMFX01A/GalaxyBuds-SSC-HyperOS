package io.github.wxxsfxyzm.codecinjector.btmode;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelUuid;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 通过 app_process64 以系统级权限直接操作 Android 17 蓝牙 Profile 策略，
 * 实现 Galaxy Buds 等 CSIP 双模耳机在 LE Audio (LC3) 与 Classic A2DP (SSC) 之间一键切换。
 */
public final class BtModeCli {
    // BluetoothProfile 常量（兼容 compileSdk 36/37）。
    private static final int PROFILE_HEADSET = 1;
    private static final int PROFILE_A2DP = 2;
    private static final int PROFILE_LE_AUDIO = 22;
    private static final int PROFILE_VOLUME_CONTROL = 23;
    private static final int PROFILE_CSIP_SET_COORDINATOR = 25;
    private static final int PROFILE_LE_AUDIO_BROADCAST_ASSISTANT = 29;

    // BluetoothProfile.CONNECTION_POLICY_* 常量。
    private static final int POLICY_FORBIDDEN = 0;
    private static final int POLICY_ALLOWED = 100;

    // BluetoothAdapter.ACTIVE_DEVICE_ALL 常量。
    private static final int ACTIVE_DEVICE_ALL = 2;

    // A2DP Sink 与 LE Audio 常用服务 UUID 前缀。
    private static final String UUID_A2DP_SINK = "0000110b";
    private static final String UUID_LE_AUDIO = "0000184e";
    private static final String UUID_CSIS = "00001846";

    private static final long PROXY_TIMEOUT_MS = 4000L;

    public static void main(String[] args) {
        String cmd = args != null && args.length > 0 ? args[0].trim().toLowerCase(Locale.ROOT) : "status";
        String requestedMac = args != null && args.length > 1 ? args[1].trim().toUpperCase(Locale.ROOT) : "";
        if ("-".equals(requestedMac) || "AUTO".equals(requestedMac)) requestedMac = "";

        Looper.prepareMainLooper();
        final Context systemCtx;
        try {
            systemCtx = obtainSystemContext();
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null) root = root.getCause();
            System.err.println(android.util.Log.getStackTraceString(t));
            System.out.println(errorJson(root.getClass().getSimpleName() + ": " + safe(root.getMessage())));
            System.exit(1);
            return;
        }
        final String finalCmd = cmd;
        final String finalMac = requestedMac;
        Thread worker = new Thread(() -> {
            int exitCode = 0;
            try {
                String json = execute(systemCtx, finalCmd, finalMac);
                System.out.println(json);
            } catch (Throwable t) {
                exitCode = 1;
                Throwable root = t;
                while (root.getCause() != null) root = root.getCause();
                System.err.println(android.util.Log.getStackTraceString(t));
                System.out.println(errorJson(root.getClass().getSimpleName() + ": " + safe(root.getMessage())));
            } finally {
                System.out.flush();
                System.err.flush();
                System.exit(exitCode);
            }
        }, "bt-mode-worker");
        worker.start();
        Looper.loop();
    }

    private static Context obtainSystemContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        return (Context) atClass.getMethod("getSystemContext").invoke(at);
    }

    private static BluetoothProfile bindProxy(BluetoothAdapter adapter, Context ctx, int profile) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<BluetoothProfile> ref = new AtomicReference<>();
        BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
            @Override public void onServiceConnected(int p, BluetoothProfile proxy) {
                ref.set(proxy);
                latch.countDown();
            }
            @Override public void onServiceDisconnected(int p) {}
        };
        try {
            if (!adapter.getProfileProxy(ctx, listener, profile)) {
                return null;
            }
            latch.await(PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return ref.get();
        } catch (Throwable ignored) {
            // 某些 Profile 服务不可用时允许降级跳过，不阻断主流程。
            return null;
        }
    }

    private static void closeProxyQuietly(BluetoothAdapter adapter, int profile, BluetoothProfile proxy) {
        if (proxy != null) {
            try {
                adapter.closeProfileProxy(profile, proxy);
            } catch (Throwable ignored) {
                // 进程即将退出，忽略关闭代理时的清理异常。
            }
        }
    }

    private static final class Proxies {
        final BluetoothAdapter adapter;
        final BluetoothA2dp a2dp;
        final BluetoothHeadset headset;
        final BluetoothProfile leAudio;
        final BluetoothProfile csip;
        final BluetoothProfile vcp;
        final BluetoothProfile bass;

        Proxies(BluetoothAdapter adapter, Context ctx) {
            this.adapter = adapter;
            this.a2dp = (BluetoothA2dp) bindProxy(adapter, ctx, PROFILE_A2DP);
            this.headset = (BluetoothHeadset) bindProxy(adapter, ctx, PROFILE_HEADSET);
            this.leAudio = bindProxy(adapter, ctx, PROFILE_LE_AUDIO);
            this.csip = bindProxy(adapter, ctx, PROFILE_CSIP_SET_COORDINATOR);
            this.vcp = bindProxy(adapter, ctx, PROFILE_VOLUME_CONTROL);
            this.bass = bindProxy(adapter, ctx, PROFILE_LE_AUDIO_BROADCAST_ASSISTANT);
        }

        void closeAll() {
            closeProxyQuietly(adapter, PROFILE_A2DP, a2dp);
            closeProxyQuietly(adapter, PROFILE_HEADSET, headset);
            closeProxyQuietly(adapter, PROFILE_LE_AUDIO, leAudio);
            closeProxyQuietly(adapter, PROFILE_CSIP_SET_COORDINATOR, csip);
            closeProxyQuietly(adapter, PROFILE_VOLUME_CONTROL, vcp);
            closeProxyQuietly(adapter, PROFILE_LE_AUDIO_BROADCAST_ASSISTANT, bass);
        }
    }

    private static BluetoothAdapter obtainAdapter(Context ctx) throws Exception {
        // app_process64 不经过 Zygote 初始化，先补齐 BluetoothServiceManager 供框架内部全局使用。
        try {
            Class<?> bsmClass = Class.forName("android.os.BluetoothServiceManager");
            java.lang.reflect.Constructor<?> bsmCtor = bsmClass.getDeclaredConstructor();
            bsmCtor.setAccessible(true);
            Object bsm = bsmCtor.newInstance();
            Class<?> bfiClass = Class.forName("android.bluetooth.BluetoothFrameworkInitializer");
            bfiClass.getMethod("setBluetoothServiceManager", bsmClass).invoke(null, bsm);
        } catch (Throwable ignored) {
            // 若已初始化则忽略重复设置异常。
        }

        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null && bm.getAdapter() != null) {
            return bm.getAdapter();
        }
        Class<?> smClass = Class.forName("android.os.ServiceManager");
        Object binder = smClass.getMethod("getService", String.class).invoke(null, "bluetooth_manager");
        if (binder == null) return null;

        Class<?> stubClass = Class.forName("android.bluetooth.IBluetoothManager$Stub");
        Class<?> ifaceClass = Class.forName("android.bluetooth.IBluetoothManager");
        Object mgr = stubClass.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
        if (mgr == null) return null;

        java.lang.reflect.Constructor<BluetoothAdapter> ctor =
                BluetoothAdapter.class.getDeclaredConstructor(ifaceClass, Context.class);
        ctor.setAccessible(true);
        return ctor.newInstance(mgr, ctx);
    }

    private static String execute(Context ctx, String cmd, String requestedMac) throws Exception {
        BluetoothAdapter adapter = obtainAdapter(ctx);
        if (adapter == null) return errorJson("无法获取 bluetooth_manager 服务");
        if (!adapter.isEnabled()) {
            int st = -1;
            try { st = adapter.getState(); } catch (Throwable ignored) {}
            return errorJson("蓝牙未开启 (state=" + st + ", uid=" + android.os.Process.myUid() + ")");
        }

        Proxies p = new Proxies(adapter, ctx);
        try {
            if (p.leAudio == null && p.a2dp == null) {
                return errorJson("无法绑定蓝牙 Profile 代理，请确认以 system/root 权限运行");
            }
            GroupSelection sel = resolveTargetGroup(p, requestedMac);
            if ("status".equals(cmd)) {
                return buildStatusJson(p, sel, true, "status", null);
            }
            if (sel.members.isEmpty()) {
                return errorJson("未找到支持 LE Audio 的已配对耳机（请先配对 Galaxy Buds）");
            }
            if ("to-lc3".equals(cmd)) {
                return switchToLc3(p, sel);
            }
            if ("to-a2dp".equals(cmd)) {
                return switchToA2dp(p, sel);
            }
            return errorJson("未知命令: " + cmd + "（支持 status | to-lc3 | to-a2dp）");
        } finally {
            p.closeAll();
        }
    }

    private static final class GroupSelection {
        final BluetoothDevice primary;
        final int groupId;
        final List<BluetoothDevice> members;

        GroupSelection(BluetoothDevice primary, int groupId, List<BluetoothDevice> members) {
            this.primary = primary;
            this.groupId = groupId;
            this.members = members;
        }
    }

    // 解析目标双模耳机及其同 CSIP 组的所有成员（例如 Buds4 Pro 左右耳两个地址）。
    private static GroupSelection resolveTargetGroup(Proxies p, String requestedMac) {
        Set<BluetoothDevice> bondedSet = p.adapter.getBondedDevices();
        List<BluetoothDevice> bonded = bondedSet == null ? new ArrayList<>() : new ArrayList<>(bondedSet);

        BluetoothDevice target = null;
        if (!requestedMac.isEmpty()) {
            for (BluetoothDevice d : bonded) {
                if (requestedMac.equalsIgnoreCase(d.getAddress())) {
                    target = d;
                    break;
                }
            }
        }
        // 1) 优先取当前 LE Audio 已连接/活跃设备。
        if (target == null && p.leAudio != null) {
            List<BluetoothDevice> leConnected = safeConnected(p.leAudio);
            if (!leConnected.isEmpty()) target = leConnected.get(0);
        }
        // 2) 其次取当前 A2DP 活跃/已连接且具备 LE Audio/CSIP 能力的设备。
        if (target == null && p.a2dp != null) {
            BluetoothDevice active = invokeDevice(p.a2dp, "getActiveDevice");
            if (active != null && isLeAudioCapable(p, active)) target = active;
            if (target == null) {
                for (BluetoothDevice d : safeConnected(p.a2dp)) {
                    if (isLeAudioCapable(p, d)) {
                        target = d;
                        break;
                    }
                }
            }
        }
        // 3) 若未连接，则从已配对列表中选支持 LE Audio + A2DP 的双模耳机。
        if (target == null) {
            for (BluetoothDevice d : bonded) {
                if (isLeAudioCapable(p, d) && hasUuidPrefix(d, UUID_A2DP_SINK)) {
                    target = d;
                    break;
                }
            }
        }
        // 4) 仍未找到则任选支持 LE Audio 的已配对设备。
        if (target == null) {
            for (BluetoothDevice d : bonded) {
                if (isLeAudioCapable(p, d)) {
                    target = d;
                    break;
                }
            }
        }
        if (target == null) {
            return new GroupSelection(null, -1, new ArrayList<>());
        }

        int groupId = getGroupId(p.leAudio, target);
        LinkedHashMap<String, BluetoothDevice> memberMap = new LinkedHashMap<>();
        memberMap.put(target.getAddress().toUpperCase(Locale.ROOT), target);

        if (groupId != -1) {
            for (BluetoothDevice d : bonded) {
                if (getGroupId(p.leAudio, d) == groupId) {
                    memberMap.put(d.getAddress().toUpperCase(Locale.ROOT), d);
                }
            }
        } else {
            // 如果 getGroupId 暂不可用，则仅匹配同设备名且同样支持 LE Audio 的配对成员。
            String targetName = safe(target.getName());
            if (!targetName.isEmpty()) {
                for (BluetoothDevice d : bonded) {
                    if (targetName.equals(safe(d.getName())) && isLeAudioCapable(p, d)) {
                        memberMap.put(d.getAddress().toUpperCase(Locale.ROOT), d);
                    }
                }
            }
        }

        // 选择支持 A2DP Sink 的那只耳机作为主耳（双模经典蓝牙入口）。
        List<BluetoothDevice> members = new ArrayList<>(memberMap.values());
        BluetoothDevice primary = target;
        if (!hasUuidPrefix(primary, UUID_A2DP_SINK)) {
            for (BluetoothDevice d : members) {
                if (hasUuidPrefix(d, UUID_A2DP_SINK)) {
                    primary = d;
                    break;
                }
            }
        }
        return new GroupSelection(primary, groupId, members);
    }

    private static boolean isLeAudioCapable(Proxies p, BluetoothDevice d) {
        if (d == null) return false;
        if (getGroupId(p.leAudio, d) != -1) return true;
        return hasUuidPrefix(d, UUID_LE_AUDIO) || hasUuidPrefix(d, UUID_CSIS);
    }

    private static boolean hasUuidPrefix(BluetoothDevice d, String prefix) {
        try {
            ParcelUuid[] uuids = d.getUuids();
            if (uuids == null) return false;
            String low = prefix.toLowerCase(Locale.ROOT);
            for (ParcelUuid u : uuids) {
                if (u != null && u.toString().toLowerCase(Locale.ROOT).startsWith(low)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 读取 UUID 失败时返回 false。
        }
        return false;
    }

    private static String switchToLc3(Proxies p, GroupSelection sel) {
        if (p.leAudio == null) return errorJson("系统未启用 LeAudioService");

        // 1. 先禁止并断开组内所有成员的经典蓝牙音频（A2DP + HFP），防止耳机抢回经典链路。
        for (BluetoothDevice d : sel.members) {
            setConnectionPolicy(p.a2dp, d, POLICY_FORBIDDEN);
            setConnectionPolicy(p.headset, d, POLICY_FORBIDDEN);
            invokeBool(p.a2dp, "disconnect", BluetoothDevice.class, d);
            invokeBool(p.headset, "disconnect", BluetoothDevice.class, d);
        }
        waitUntilClassicDisconnected(p, sel.members, 2800L);

        // 2. 开启组内所有成员的 LE Audio 及其协同 Profile（CSIP / VCP / BASS）。
        for (BluetoothDevice d : sel.members) {
            setConnectionPolicy(p.leAudio, d, POLICY_ALLOWED);
            setConnectionPolicy(p.csip, d, POLICY_ALLOWED);
            setConnectionPolicy(p.vcp, d, POLICY_ALLOWED);
            setConnectionPolicy(p.bass, d, POLICY_ALLOWED);
        }
        trySetPreferredAudioProfiles(p.adapter, sel.primary, true);

        // 3. 主动拉起 LE Audio 连接并内置最多 3 轮重试，每轮持续检测并清理偷跑的 Classic 回连。
        BluetoothDevice connectedLe = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            for (BluetoothDevice d : sel.members) {
                invokeBool(p.leAudio, "connect", BluetoothDevice.class, d);
            }
            long deadline = System.currentTimeMillis() + 3600L;
            while (System.currentTimeMillis() < deadline) {
                connectedLe = findConnectedMember(p.leAudio, sel.members);
                if (connectedLe != null) break;
                // 若耳机在建链窗口内偷跑回连 A2DP，立即打断。
                BluetoothDevice rogueA2dp = findConnectedMember(p.a2dp, sel.members);
                if (rogueA2dp != null) {
                    setConnectionPolicy(p.a2dp, rogueA2dp, POLICY_FORBIDDEN);
                    invokeBool(p.a2dp, "disconnect", BluetoothDevice.class, rogueA2dp);
                    invokeBool(p.headset, "disconnect", BluetoothDevice.class, rogueA2dp);
                }
                sleepQuietly(350L);
            }
            if (connectedLe != null) break;
        }

        if (connectedLe != null) {
            // 激活 LE Audio 输出路由，等待编码器状态就绪。
            invokeBool(p.leAudio, "setActiveDevice", BluetoothDevice.class, connectedLe);
            trySetAdapterActiveDevice(p.adapter, connectedLe);
            sleepQuietly(800L);
            return buildStatusJson(p, sel, true, "lc3_connected", null);
        }
        return buildStatusJson(p, sel, false, "lc3_timeout",
                "已将策略切换为 LE Audio，但耳机未在 11 秒内响应（请确认双耳已取出佩戴且未放回充电盒）");
    }

    private static String switchToA2dp(Proxies p, GroupSelection sel) {
        if (p.a2dp == null) return errorJson("系统未启用 A2dpService");

        // 1. 先禁止并断开组内所有成员的 LE Audio 相关 Profile。
        for (BluetoothDevice d : sel.members) {
            setConnectionPolicy(p.leAudio, d, POLICY_FORBIDDEN);
            setConnectionPolicy(p.csip, d, POLICY_FORBIDDEN);
            setConnectionPolicy(p.vcp, d, POLICY_FORBIDDEN);
            setConnectionPolicy(p.bass, d, POLICY_FORBIDDEN);
            invokeBool(p.leAudio, "disconnect", BluetoothDevice.class, d);
        }
        waitUntilProfileDisconnected(p.leAudio, sel.members, 2500L);

        // 2. 仅恢复主耳的 A2DP 与 HFP 策略为 ALLOWED，其余从耳保持 FORBIDDEN（与原厂一致）。
        for (BluetoothDevice d : sel.members) {
            int policy = d.getAddress().equalsIgnoreCase(sel.primary.getAddress()) ? POLICY_ALLOWED : POLICY_FORBIDDEN;
            setConnectionPolicy(p.a2dp, d, policy);
            setConnectionPolicy(p.headset, d, policy);
        }
        trySetPreferredAudioProfiles(p.adapter, sel.primary, false);

        // 3. 主动拉起主耳 Classic A2DP + HFP 连接并等待就绪。
        BluetoothDevice connectedA2dp = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            invokeBool(p.a2dp, "connect", BluetoothDevice.class, sel.primary);
            invokeBool(p.headset, "connect", BluetoothDevice.class, sel.primary);
            long deadline = System.currentTimeMillis() + 3400L;
            while (System.currentTimeMillis() < deadline) {
                connectedA2dp = findConnectedMember(p.a2dp, sel.members);
                if (connectedA2dp != null) break;
                sleepQuietly(350L);
            }
            if (connectedA2dp != null) break;
        }

        if (connectedA2dp != null) {
            invokeBool(p.a2dp, "setActiveDevice", BluetoothDevice.class, connectedA2dp);
            trySetAdapterActiveDevice(p.adapter, connectedA2dp);
            sleepQuietly(700L);
            return buildStatusJson(p, sel, true, "a2dp_connected", null);
        }
        return buildStatusJson(p, sel, false, "a2dp_timeout",
                "已将策略恢复为经典 A2DP，但耳机未在 10 秒内回连（请确认耳机已佩戴）");
    }

    private static void waitUntilClassicDisconnected(Proxies p, List<BluetoothDevice> members, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (findConnectedMember(p.a2dp, members) == null && findConnectedMember(p.headset, members) == null) {
                sleepQuietly(450L);
                return;
            }
            sleepQuietly(250L);
        }
    }

    private static void waitUntilProfileDisconnected(BluetoothProfile proxy, List<BluetoothDevice> members, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (findConnectedMember(proxy, members) == null) {
                sleepQuietly(400L);
                return;
            }
            sleepQuietly(250L);
        }
    }

    private static BluetoothDevice findConnectedMember(BluetoothProfile proxy, List<BluetoothDevice> members) {
        if (proxy == null || members.isEmpty()) return null;
        Set<String> set = new LinkedHashSet<>();
        for (BluetoothDevice d : members) set.add(d.getAddress().toUpperCase(Locale.ROOT));
        for (BluetoothDevice d : safeConnected(proxy)) {
            if (set.contains(d.getAddress().toUpperCase(Locale.ROOT))) return d;
        }
        return null;
    }

    private static List<BluetoothDevice> safeConnected(BluetoothProfile proxy) {
        if (proxy == null) return new ArrayList<>();
        try {
            List<BluetoothDevice> list = proxy.getConnectedDevices();
            return list == null ? new ArrayList<>() : list;
        } catch (Throwable ignored) {
            // 读取已连接列表异常时按空列表处理。
            return new ArrayList<>();
        }
    }

    private static int getGroupId(BluetoothProfile leAudio, BluetoothDevice device) {
        if (leAudio == null || device == null) return -1;
        try {
            Method m = leAudio.getClass().getMethod("getGroupId", BluetoothDevice.class);
            Object v = m.invoke(leAudio, device);
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int getConnectionPolicy(BluetoothProfile proxy, BluetoothDevice device) {
        if (proxy == null || device == null) return -1;
        try {
            Method m = proxy.getClass().getMethod("getConnectionPolicy", BluetoothDevice.class);
            Object v = m.invoke(proxy, device);
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean setConnectionPolicy(BluetoothProfile proxy, BluetoothDevice device, int policy) {
        if (proxy == null || device == null) return false;
        try {
            Method m = proxy.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class);
            Object v = m.invoke(proxy, device, policy);
            return Boolean.TRUE.equals(v);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void trySetPreferredAudioProfiles(BluetoothAdapter adapter, BluetoothDevice device, boolean preferLeAudio) {
        if (adapter == null || device == null) return;
        try {
            Bundle b = new Bundle();
            // BluetoothAdapter.AUDIO_MODE_OUTPUT_ONLY / AUDIO_MODE_DUPLEX 对应框架字符串键。
            b.putInt("audio_mode_output_only", preferLeAudio ? PROFILE_LE_AUDIO : PROFILE_A2DP);
            b.putInt("audio_mode_duplex", preferLeAudio ? PROFILE_LE_AUDIO : PROFILE_HEADSET);
            Method m = adapter.getClass().getMethod("setPreferredAudioProfiles", BluetoothDevice.class, Bundle.class);
            m.invoke(adapter, device, b);
        } catch (Throwable ignored) {
            // 不同厂商 ROM 的 PreferredAudioProfiles 策略可能受限，忽略即可，核心依赖 Profile Policy。
        }
    }

    private static void trySetAdapterActiveDevice(BluetoothAdapter adapter, BluetoothDevice device) {
        if (adapter == null || device == null) return;
        try {
            Method m = adapter.getClass().getMethod("setActiveDevice", BluetoothDevice.class, int.class);
            m.invoke(adapter, device, ACTIVE_DEVICE_ALL);
        } catch (Throwable ignored) {
            // 部分版本仅需各 Profile 自身的 setActiveDevice。
        }
    }

    private static BluetoothDevice invokeDevice(Object target, String method) {
        if (target == null) return null;
        try {
            Object v = target.getClass().getMethod(method).invoke(target);
            return v instanceof BluetoothDevice ? (BluetoothDevice) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeBool(Object target, String method, Class<?> argType, Object arg) {
        if (target == null || arg == null) return false;
        try {
            Object v = target.getClass().getMethod(method, argType).invoke(target, arg);
            return Boolean.TRUE.equals(v);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<BluetoothDevice> invokeDeviceList(Object target, String method) {
        if (target == null) return new ArrayList<>();
        try {
            Object v = target.getClass().getMethod(method).invoke(target);
            return v instanceof List ? (List<BluetoothDevice>) v : new ArrayList<>();
        } catch (Throwable ignored) {
            return new ArrayList<>();
        }
    }

    // 通过 IBluetoothLeAudio.getCodecStatus 读取实时 LC3 采样率、帧长、单帧字节数和估算码率。
    private static Map<String, Object> readLeCodecInfo(BluetoothProfile leAudio, int groupId) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (leAudio == null || groupId == -1) return out;
        try {
            Method getService = leAudio.getClass().getDeclaredMethod("getService");
            getService.setAccessible(true);
            Object svc = getService.invoke(leAudio);
            if (svc == null) return out;

            Object attr = null;
            try {
                java.lang.reflect.Field f = leAudio.getClass().getDeclaredField("mAttributionSource");
                f.setAccessible(true);
                attr = f.get(leAudio);
            } catch (Throwable ignored) {
                // 若字段名有差异则尝试从 BluetoothAdapter 取。
            }
            if (attr == null) return out;

            Method getCodec = svc.getClass().getMethod("getCodecStatus", int.class, attr.getClass());
            Object status = getCodec.invoke(svc, groupId, attr);
            if (status == null) return out;

            Object outCfg = status.getClass().getMethod("getOutputCodecConfig").invoke(status);
            if (outCfg == null) return out;

            String codecName = String.valueOf(outCfg.getClass().getMethod("getCodecName").invoke(outCfg));
            int srFlag = (Integer) outCfg.getClass().getMethod("getSampleRate").invoke(outCfg);
            int bitsFlag = (Integer) outCfg.getClass().getMethod("getBitsPerSample").invoke(outCfg);
            int chFlag = (Integer) outCfg.getClass().getMethod("getChannelCount").invoke(outCfg);
            int fdFlag = (Integer) outCfg.getClass().getMethod("getFrameDuration").invoke(outCfg);
            int octets = (Integer) outCfg.getClass().getMethod("getOctetsPerFrame").invoke(outCfg);

            int sampleRate = mapLeSampleRate(srFlag);
            int bits = mapLeBits(bitsFlag);
            int channels = mapLeChannels(chFlag);
            int frameUs = mapLeFrameDurationUs(fdFlag);
            long perEarBitrateBps = 0;
            if (octets > 0 && frameUs > 0) {
                int ch = channels > 0 ? channels : 1;
                perEarBitrateBps = Math.round((octets * 8.0 * ch * 1_000_000.0) / frameUs);
            }
            out.put("codec_name", codecName);
            out.put("sample_rate", sampleRate);
            out.put("bits_per_sample", bits);
            out.put("channels", channels);
            out.put("frame_duration_us", frameUs);
            out.put("octets_per_frame", octets);
            out.put("per_ear_bitrate_bps", perEarBitrateBps);
        } catch (Throwable ignored) {
            // 某些非播放态下 LeAudioService 尚未配置音频流，忽略并由调用方显示待机。
        }
        return out;
    }

    // 映射 BluetoothLeAudioCodecConfig.SAMPLE_RATE_* 位掩码到 Hz。
    private static int mapLeSampleRate(int flag) {
        switch (flag) {
            case 1 << 0: return 8000;
            case 1 << 1: return 11025;
            case 1 << 2: return 16000;
            case 1 << 3: return 22050;
            case 1 << 4: return 24000;
            case 1 << 5: return 32000;
            case 1 << 6: return 44100;
            case 1 << 7: return 48000;
            case 1 << 8: return 88200;
            case 1 << 9: return 96000;
            case 1 << 10: return 176400;
            case 1 << 11: return 192000;
            case 1 << 12: return 384000;
            default: return 0;
        }
    }

    private static int mapLeBits(int flag) {
        switch (flag) {
            case 1 << 0: return 16;
            case 1 << 1: return 24;
            case 1 << 2: return 32;
            default: return 0;
        }
    }

    private static int mapLeChannels(int flag) {
        if ((flag & (1 << 1)) != 0) return 2;
        if ((flag & (1 << 0)) != 0) return 1;
        return 0;
    }

    private static int mapLeFrameDurationUs(int flag) {
        switch (flag) {
            case 1 << 0: return 7500;
            case 1 << 1: return 10000;
            case 1 << 2: return 20000;
            default: return 0;
        }
    }

    private static String buildStatusJson(Proxies p, GroupSelection sel, boolean ok, String step, String error) {
        BluetoothDevice primary = sel.primary;
        BluetoothDevice leConnected = findConnectedMember(p.leAudio, sel.members);
        int leConnectedCount = countConnectedMembers(p.leAudio, sel.members);
        BluetoothDevice a2dpConnected = findConnectedMember(p.a2dp, sel.members);

        List<BluetoothDevice> leActives = invokeDeviceList(p.leAudio, "getActiveDevices");
        boolean leActive = false;
        for (BluetoothDevice d : leActives) {
            if (d != null && containsDevice(sel.members, d)) {
                leActive = true;
                break;
            }
        }
        BluetoothDevice a2dpActiveDev = invokeDevice(p.a2dp, "getActiveDevice");
        boolean a2dpActive = a2dpActiveDev != null && containsDevice(sel.members, a2dpActiveDev);

        int effectiveGroup = sel.groupId;
        if (effectiveGroup == -1 && leConnected != null) effectiveGroup = getGroupId(p.leAudio, leConnected);
        Map<String, Object> codec = leConnected != null ? readLeCodecInfo(p.leAudio, effectiveGroup) : new LinkedHashMap<>();
        int lc3Channels = ((Number) codec.getOrDefault("channels", 0)).intValue();
        long perEarBps = ((Number) codec.getOrDefault("per_ear_bitrate_bps", 0L)).longValue();
        // 双耳独立 CIS（每只耳机 1 声道）时，总立体声码率为单耳码率乘以在线耳机数。
        long totalLc3Bps = (lc3Channels == 1 && leConnectedCount >= 2) ? perEarBps * leConnectedCount : perEarBps;

        StringBuilder sb = new StringBuilder(420);
        sb.append('{');
        sb.append("\"ok\":").append(ok);
        sb.append(",\"step\":").append(q(step));
        if (error != null && !error.isEmpty()) sb.append(",\"error\":").append(q(error));
        sb.append(",\"target_mac\":").append(q(primary == null ? "" : primary.getAddress()));
        sb.append(",\"target_name\":").append(q(primary == null ? "" : safe(primary.getName())));
        sb.append(",\"group_id\":").append(effectiveGroup);
        sb.append(",\"group_members\":[");
        for (int i = 0; i < sel.members.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(q(sel.members.get(i).getAddress()));
        }
        sb.append(']');
        sb.append(",\"a2dp_connected\":").append(a2dpConnected != null);
        sb.append(",\"a2dp_active\":").append(a2dpActive);
        sb.append(",\"a2dp_policy\":").append(getConnectionPolicy(p.a2dp, primary));
        sb.append(",\"le_audio_connected\":").append(leConnected != null);
        sb.append(",\"le_audio_connected_count\":").append(leConnectedCount);
        sb.append(",\"le_audio_active\":").append(leActive);
        sb.append(",\"le_audio_policy\":").append(getConnectionPolicy(p.leAudio, primary));
        sb.append(",\"lc3_codec\":").append(q(String.valueOf(codec.getOrDefault("codec_name", leConnected != null ? "LC3" : ""))));
        sb.append(",\"lc3_sample_rate\":").append(codec.getOrDefault("sample_rate", 0));
        sb.append(",\"lc3_bits\":").append(codec.getOrDefault("bits_per_sample", 0));
        sb.append(",\"lc3_channels\":").append(lc3Channels);
        sb.append(",\"lc3_frame_duration_us\":").append(codec.getOrDefault("frame_duration_us", 0));
        sb.append(",\"lc3_octets_per_frame\":").append(codec.getOrDefault("octets_per_frame", 0));
        sb.append(",\"lc3_per_ear_bitrate_bps\":").append(perEarBps);
        sb.append(",\"lc3_bitrate_bps\":").append(totalLc3Bps);
        sb.append('}');
        return sb.toString();
    }

    private static int countConnectedMembers(BluetoothProfile proxy, List<BluetoothDevice> members) {
        if (proxy == null || members.isEmpty()) return 0;
        Set<String> set = new LinkedHashSet<>();
        for (BluetoothDevice d : members) set.add(d.getAddress().toUpperCase(Locale.ROOT));
        int count = 0;
        for (BluetoothDevice d : safeConnected(proxy)) {
            if (set.contains(d.getAddress().toUpperCase(Locale.ROOT))) count++;
        }
        return count;
    }

    private static boolean containsDevice(List<BluetoothDevice> list, BluetoothDevice target) {
        if (target == null) return false;
        String addr = target.getAddress();
        for (BluetoothDevice d : list) {
            if (addr.equalsIgnoreCase(d.getAddress())) return true;
        }
        return false;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String errorJson(String message) {
        return "{\"ok\":false,\"error\":" + q(message) + "}";
    }

    private static String q(String s) {
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"' || c == '\\') sb.append('\\').append(c);
                else if (c == '\n') sb.append("\\n");
                else if (c == '\r') sb.append("\\r");
                else if (c < 0x20) sb.append(' ');
                else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
