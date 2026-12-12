package io.github.korenkrita.simulsub.hook;

import android.app.Activity;
import android.app.Instrumentation;
import android.media.AudioTrack;
import java.nio.ByteBuffer;
import android.content.Context;
import android.content.Intent;
import java.util.HashSet;
import java.util.Set;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** TikTok LIVE lifecycle detector bundled into the SimulSub application APK. */
public final class TikTokHook implements IXposedHookLoadPackage {
    private static final String TAG = "[SimulSubHook] ";
    private static final String TIKTOK = "com.zhiliaoapp.musically";
    private static final String ACTION = "io.github.korenkrita.simulsub.action.TIKTOK_ROOM_EVENT";
    private static final String APP = "io.github.korenkrita.simulsub";
    private static final String LIVE_ACTIVITY = "com.ss.android.ugc.aweme.live.LivePlayActivity";
    private static final String LIVE_FRAGMENT = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment";
    private static final String ROOM_FRAGMENT = "com.bytedance.android.livesdk.LiveRoomFragment";
    private static final Set<String> INSTALLED = new HashSet<>();
    private static volatile boolean firstAudioWriteLogged = false;
    private static volatile String currentProcessName = "unknown";

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TIKTOK.equals(lp.packageName)) return;
        currentProcessName = lp.processName;
        XposedBridge.log(TAG + "loaded in TikTok process " + lp.processName + "; pid=" + android.os.Process.myPid());
        HookPcmSocketClient.start();
        hookAudioTrackWrites();
        hookActivityLifecycle();
        hookLiveFragment(lp.classLoader, LIVE_FRAGMENT, new String[] {
            "onResume", "onPause", "onReveal", "onConceal", "startRoom", "endRoom",
            "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged"
        });
        hookLiveFragment(lp.classLoader, ROOM_FRAGMENT, new String[] {
            "onResume", "onPause", "setup", "startRoom", "endRoom",
            "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged"
        });
    }


    /**
     * Capture successful PCM16 AudioTrack writes after Android accepted them. Work is copied to a
     * bounded queue; socket I/O is performed by HookPcmSocketClient's worker, never on this thread.
     */
    private void hookAudioTrackWrites() {
        try {
            XposedBridge.hookAllMethods(AudioTrack.class, "write", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.getResult() instanceof Integer)) return;
                        int written = (Integer) p.getResult();
                        if (written <= 0 || p.args == null || p.args.length < 3) return;
                        AudioTrack track = (AudioTrack) p.thisObject;
                        if (!firstAudioWriteLogged) {
                            firstAudioWriteLogged = true;
                            Object payload = p.args[0];
                            XposedBridge.log(TAG + "first AudioTrack.write pid=" + android.os.Process.myPid()
                                + " process=" + currentProcessName
                                + " encoding=" + track.getAudioFormat()
                                + " rate=" + track.getSampleRate()
                                + " channels=" + track.getChannelCount()
                                + " payload=" + (payload == null ? "null" : payload.getClass().getSimpleName())
                                + " written=" + written);
                        }
                        int offset = p.args[1] instanceof Integer ? (Integer) p.args[1] : 0;
                        Object data = p.args[0];
                        if (data instanceof short[]) {
                            short[] pcm = (short[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerShorts(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof float[]) {
                            float[] pcm = (float[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerFloats(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof byte[]) {
                            byte[] pcm = (byte[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerBytes(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof ByteBuffer) {
                            HookPcmSocketClient.offerByteBuffer(track, (ByteBuffer) data, written);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "AudioTrack PCM capture skipped: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked AudioTrack.write PCM16 overloads");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "AudioTrack hook failed: " + t);
        }
    }

    private void hookActivityLifecycle() {
        try {
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnResume", Activity.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Activity a = (Activity) p.args[0];
                        if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName()))
                            emit("LIVE_FRAGMENT_VISIBLE", LIVE_ACTIVITY, "activityResume", false);
                    }
                });
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnPause", Activity.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Activity a = (Activity) p.args[0];
                        if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName()))
                            emit("LIVE_FRAGMENT_HIDDEN", LIVE_ACTIVITY, "activityPause", false);
                    }
                });
        } catch (Throwable t) { XposedBridge.log(TAG + "activity hook failed: " + t); }
    }

    private void hookLiveFragment(ClassLoader loader, String className, String[] methods) {
        try {
            Class<?> type = XposedHelpers.findClass(className, loader);
            for (String method : methods) {
                String key = className + "#" + method;
                if (!INSTALLED.add(key)) continue;
                try {
                    Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(type, method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            boolean force = isNewRoomMethod(method);
                            String event = isHiddenMethod(method) ? "LIVE_FRAGMENT_HIDDEN" : "LIVE_FRAGMENT_VISIBLE";
                            emit(event, className, method, force);
                        }
                    });
                    if (hooks == null || hooks.isEmpty()) XposedBridge.log(TAG + "method unavailable: " + key);
                    else XposedBridge.log(TAG + "hooked " + key + " x" + hooks.size());
                } catch (Throwable t) { XposedBridge.log(TAG + "hook failed " + key + ": " + t); }
            }
        } catch (Throwable t) { XposedBridge.log(TAG + "class unavailable " + className + ": " + t); }
    }

    private static boolean isNewRoomMethod(String m) {
        return "startRoom".equals(m) || "enterRoom".equals(m) || "onRoomEnter".equals(m)
            || "onRoomStart".equals(m) || "onRoomChanged".equals(m);
    }
    private static boolean isHiddenMethod(String m) {
        return "onConceal".equals(m) || "endRoom".equals(m) || "onPause".equals(m);
    }

    private void emit(String type, String owner, String method, boolean forceNewRoom) {
        try {
            Class<?> thread = XposedHelpers.findClass("android.app.ActivityThread", null);
            Context context = (Context) XposedHelpers.callStaticMethod(thread, "currentApplication");
            if (context == null) return;
            Intent event = new Intent(ACTION).setPackage(APP);
            event.putExtra("type", type);
            event.putExtra("owner", owner);
            event.putExtra("method", method);
            event.putExtra("force_new_room", forceNewRoom);
            event.putExtra("time", System.currentTimeMillis());
            context.sendBroadcast(event);
            XposedBridge.log(TAG + type + " " + owner + "#" + method + " force=" + forceNewRoom);
        } catch (Throwable t) { XposedBridge.log(TAG + "broadcast failed: " + t); }
    }
}