/*
 * Copyright (C) 2011 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.droidlogic.miracast;

import java.lang.reflect.Method;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.SharedPreferences;
import android.net.NetworkInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.WifiP2pWfdInfo;
import android.net.wifi.p2p.WifiP2pManager.ActionListener;
import android.net.wifi.p2p.WifiP2pManager.Channel;
import android.net.wifi.p2p.WifiP2pManager.ChannelListener;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.os.Looper;
import android.os.UserHandle;
import android.os.PowerManager;
import android.os.SystemProperties;
import android.os.FileObserver;
import android.os.FileUtils;
import android.provider.Settings;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Surface;
import android.view.View;
import android.view.View.OnClickListener;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.Toast;
import android.media.AudioManager;
import android.media.MediaPlayer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Timer;
import java.util.TimerTask;
import java.util.StringTokenizer;
import java.util.Enumeration;
import java.net.NetworkInterface;
import java.net.InetAddress;

import com.droidlogic.miracast.uibc.UibcSocket;
import com.droidlogic.miracast.WiFiDirectMainActivity;

public class SinkActivity extends Activity {
    public static final String TAG                  = "aml" + SinkActivity.class.getSimpleName();
    public static final String KEY_IP               = "ip";
    public static final String KEY_PORT             = "port";
    private static final String PROP_UIBC_CFG = "vendor.miracast.uibc.cfg";
    private static final String PROP_UIBC_ENABLED = "vendor.miracast.uibc.enabled";
    private static final String PROP_UIBC_USER_SUPPORT = "persist.vendor.miracast.uibc_support";
    private static final String UIBC_CATEGORY_HIDC = "HIDC";
    private static final String UIBC_HIDC_MOUSE_USB = "Mouse/USB";

    private String strSessionID = null;
    private String strIP = null;

    private String mIP;
    private String mPort;
    private boolean mMiracastRunning = false;
    private PowerManager.WakeLock mWakeLock;
    private MiracastThread mMiracastThread = null;
    private Handler mMiracastHandler = null;
    private boolean isHD = false;
    private SurfaceView mSurfaceView;
    protected Handler mSessionHandler;

    private View mRootView;

    private int certBtnState                         = 0; // 0: none oper, 1:play, 2:pause
    private boolean mEnterStandby                    = false;
    private static final int CMD_MIRACAST_FINISHVIEW = 1;
    private static final int CMD_MIRACAST_EXIT       = 2;
    private MediaPlayer mMediaPlayer;

    private Thread mUibcPollingThread;
    private volatile boolean mUibcPolling = false;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;
    private volatile String mUibcCategory = "";
    private volatile String mUibcHidcCaps = "";
    private volatile String mUibcGenericCaps = "";
    private volatile boolean mUibcSessionEnabled = false;
    private volatile int mNegotiatedUibcPort = 0;
    private String mUibcPhoneIp = null;
    private int mLastMouseX = 0;
    private int mLastMouseY = 0;
    private boolean mHasLastMousePosition = false;
    private boolean mHidcMousePressed = false;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action.equals(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)) {
                NetworkInfo networkInfo = (NetworkInfo) intent
                        .getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);

                Log.d(TAG, "P2P connection changed isConnected:" + networkInfo.isConnected() + " mMiracastRunning:" + mMiracastRunning);
                if (!networkInfo.isConnected() && mMiracastRunning) {
                    stopMiracast(true);
                    finishView();
                }
            } else if (action.equals(Intent.ACTION_SCREEN_OFF)) {
                Log.d(TAG, "ACTION_SCREEN_OFF");
                mEnterStandby = true;
            } else if (action.equals(Intent.ACTION_SCREEN_ON)) {
                Log.e(TAG, "ACTION_SCREEN_ON");
                if (mEnterStandby) {
                    if (mMiracastRunning) {
                        stopMiracast(true);
                        finishView();
                    }
                    mEnterStandby = false;
                }
            }
        }
    };

    private void finishView() {
        Log.e(TAG, "finishView");
        Message msg = Message.obtain();
        msg.what = CMD_MIRACAST_FINISHVIEW;
        mSessionHandler.sendMessage(msg);
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setContentView(R.layout.sink);
        this.setVolumeControlStream(AudioManager.STREAM_MUSIC);
        mSurfaceView = (SurfaceView) findViewById(R.id.wifiDisplaySurface);
        mRootView = (View) findViewById(R.id.rootView);
        mSurfaceView.getHolder().addCallback(new SurfaceCallback());
        mSurfaceView.getHolder().setKeepScreenOn(true);
        mSurfaceView.getHolder().setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);

        Intent intent = getIntent();
        Bundle bundle = intent.getExtras();
        mPort = bundle.getString(KEY_PORT);
        mIP = bundle.getString(KEY_IP);
        isHD = bundle.getBoolean(WiFiDirectMainActivity.HRESOLUTION_DISPLAY);
        MiracastThread mMiracastThread = new MiracastThread();
        new Thread(mMiracastThread).start();
        synchronized (mMiracastThread) {
            while (null == mMiracastHandler) {
                try {
                    mMiracastThread.wait();
                } catch (InterruptedException e) {
                }
            }
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, TAG);
        mWakeLock.acquire();
        /*
        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        intentFilter.addAction(Intent.ACTION_SCREEN_ON);
        intentFilter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(mReceiver, intentFilter);
        */
        mSessionHandler = new Handler() {
            @Override
            public void handleMessage(Message msg) {
                Log.d(TAG, "handleMessage, msg.what=" + msg.what);
                switch (msg.what) {
                    case CMD_MIRACAST_FINISHVIEW:
                        Window window = getWindow();
                        WindowManager.LayoutParams wl = window.getAttributes();
                        wl.alpha = 0.0f;
                        window.setAttributes(wl);
                        Intent homeIntent = new Intent(SinkActivity.this, WiFiDirectMainActivity.class);
                        homeIntent.setFlags(Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT);
                        SinkActivity.this.startActivity(homeIntent);
                        SinkActivity.this.finish();
                        break;
                    case CMD_MIRACAST_EXIT:
                        certBtnState = 0;
                        unregisterReceiver(mReceiver);
                        stopMiracast(true);
                        if (mWakeLock != null && mWakeLock.isHeld()) {
                            Log.d(TAG, "release mWakeLock");
                            mWakeLock.release();
                        }

                        quitLoop();
                        break;
                }
            }
        };
    }

    protected void onDestroy() {
        super.onDestroy();
        if (mSessionHandler != null) {
            mSessionHandler.removeCallbacksAndMessages(null);
        }
        mSessionHandler = null;
        Log.d(TAG, "Sink Activity destory");
    }

    /**
     * register the BroadcastReceiver with the intent values to be matched
     */
    @Override
    public void onResume() {
        super.onResume();
        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        intentFilter.addAction(Intent.ACTION_SCREEN_ON);
        intentFilter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(mReceiver, intentFilter);
        Log.d(TAG, "sink activity onResume");
    }

    private String getlocalip() {
        StringBuilder IFCONFIG = new StringBuilder();
        String ipAddr = "192.168.43.1";
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface
                    .getNetworkInterfaces(); en.hasMoreElements();) {
                NetworkInterface intf = en.nextElement();
                for (Enumeration<InetAddress> enumIpAddr = intf
                        .getInetAddresses(); enumIpAddr.hasMoreElements();) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress()
                            && !inetAddress.isLinkLocalAddress()
                            && inetAddress.isSiteLocalAddress()) {
                        IFCONFIG.append(inetAddress.getHostAddress().toString());
                        ipAddr = IFCONFIG.toString();
                    }
                }
            }
        } catch (Exception ex) {
        }
        return ipAddr;
    }

    @Override
    public void onPause() {
        super.onPause();

        if (mSessionHandler != null) {
            Message msg = Message.obtain();
            msg.what = CMD_MIRACAST_EXIT;
            mSessionHandler.sendMessage(msg);
        }
        Log.d(TAG, " end sink activity onPause");
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        Log.d(TAG, "onKeyDown miracast running:" + mMiracastRunning + " keyCode:" + keyCode + " event:" + event);
        if (mMiracastRunning) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_VOLUME_UP:
                case KeyEvent.KEYCODE_VOLUME_DOWN:
                case KeyEvent.KEYCODE_VOLUME_MUTE:
                    break;
                case KeyEvent.KEYCODE_BACK:
                    return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        Log.d(TAG, "onKeyUp miracast running:" + mMiracastRunning + " keyCode:" + keyCode + " event:" + event);
        if (mMiracastRunning) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_VOLUME_UP:
                case KeyEvent.KEYCODE_VOLUME_DOWN:
                case KeyEvent.KEYCODE_VOLUME_MUTE:
                    break;
                case KeyEvent.KEYCODE_HOME:
                    stopMiracast(true);
                    break;
                case KeyEvent.KEYCODE_MENU:
                case KeyEvent.KEYCODE_BACK:
                    exitMiracastDialog();
                    return true;
            }
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
    }

    private void exitMiracastDialog() {
        new AlertDialog.Builder(this).setTitle(R.string.dlg_title)
                .setItems(
                        new String[] { getString(R.string.disconnect_sink), getString(R.string.play_sink),
                                getString(R.string.pause_sink) },
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface arg0, int arg1) {
                                switch (arg1) {
                                    case 0:
                                        try {
                                            stopMiracast(true);
                                            finishView();
                                        } catch (Exception e) {
                                            e.printStackTrace();
                                        }
                                        break;
                                    case 1:
                                        if (certBtnState == 2) {
                                            try {
                                                mMediaPlayer.start();
                                                certBtnState = 1;
                                            } catch (Exception e) {
                                                e.printStackTrace();
                                            }
                                        }
                                        break;
                                    case 2:
                                        if (certBtnState != 2) {
                                            try {
                                                mMediaPlayer.pause();
                                                certBtnState = 2;
                                            } catch (Exception e) {
                                                e.printStackTrace();
                                            }
                                        }
                                        break;
                                    default:
                                        break;
                                }
                            }
                        })
                .setNegativeButton("cancel", null).show();
    }

    public void startMiracast(String ip, String port) {
        Log.d(TAG, "start miracast isRunning:" + mMiracastRunning + " IP:" + ip + ":" + port);
        mMiracastRunning = true;
        certBtnState = 1;
        Message msg = Message.obtain();
        msg.what = CMD_MIRACAST_START;
        Bundle data = msg.getData();
        data.putString(KEY_IP, ip);
        data.putString(KEY_PORT, port);
        if (mMiracastHandler != null) {
            mMiracastHandler.sendMessage(msg);
        }
    }

    /**
     * client or owner stop miracast
     * client stop miracast, only need open graphic layer
     */
    public void stopMiracast(boolean owner) {
        Log.d(TAG, "stop miracast running:" + mMiracastRunning + ",owner:" + owner);
        if (mMiracastRunning) {
            try {
                mUibcPolling = false;
                resetHidcMouseState();
                clearUibcSessionProperties();
                UibcSocket.getInstance().disconnect();

                Message msg = Message.obtain();
                msg.what = CMD_MIRACAST_STOP;
                if (mMiracastHandler != null)
                    mMiracastHandler.sendMessage(msg);
                mMiracastRunning = false;
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        mIP = null;
        mPort = null;
    }

    private final int CMD_MIRACAST_START = 10;
    private final int CMD_MIRACAST_STOP = 11;

    class MiracastThread implements Runnable {
        public void run() {
            Looper.prepare();
            Log.v(TAG, "miracast thread run");
            mMiracastHandler = new Handler() {
                public void handleMessage(Message msg) {
                    switch (msg.what) {
                        case CMD_MIRACAST_START: {
                            try {
                                Bundle data = msg.getData();
                                String ip = data.getString(KEY_IP);
                                String port = data.getString(KEY_PORT);

                                String wfdUrl = "wfd://" + ip + ":" + port;
                                Log.d(TAG, "Starting MediaPlayer: " + wfdUrl);

                                if (isUibcEnabled()) {
                                    startUibcPortPolling(ip);
                                } else {
                                    Log.i(TAG, "[UIBC] Feature disabled by user property: "
                                            + PROP_UIBC_USER_SUPPORT);
                                }

                                mMediaPlayer = new MediaPlayer();
                                mMediaPlayer.setDataSource(wfdUrl);

                                // Monitor changes in real video stream resolution for proportional
                                // scaling of UIBC coordinates
                                mMediaPlayer.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                                    @Override
                                    public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
                                        mVideoWidth = width;
                                        mVideoHeight = height;
                                        Log.d(TAG, "[UIBC] Video size updated to: " + width + "x" + height);
                                    }
                                });

                                mMediaPlayer.prepareAsync();
                                mMediaPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                                    public boolean onError(MediaPlayer mp, int what, int extra) {
                                        Log.e(TAG, "Receive a error mp is" + mp + " what is " + what + " extra is "
                                                + extra);
                                        stopMiracast(true);
                                        finishView();
                                        return true;
                                    }
                                });
                                mMediaPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                                    public void onPrepared(MediaPlayer mp) {
                                        mp.start();
                                        mp.setDisplay(mSurfaceView.getHolder());
                                    }
                                });
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                            break;
                        }
                        case CMD_MIRACAST_STOP: {
                            mMediaPlayer.stop();
                            mMediaPlayer.release();
                            break;
                        }
                        default:
                            break;
                    }
                }
            };
            synchronized (this) {
                notifyAll();
            }
            Looper.loop();
        }
    };

    public void quitLoop() {
        if (mMiracastHandler != null && mMiracastHandler.getLooper() != null) {
            Log.v(TAG, "miracast thread quit");
            mMiracastHandler.removeCallbacksAndMessages(null);
            mMiracastHandler.getLooper().quit();
            mMiracastHandler = null;
        }
    }

    /**
     * [UIBC-HOOK] Called when AmNuPlayer C++ completes M4 UIBC port negotiation to establish the data channel.
     * After the AmNuPlayer source code is ready, this can be changed to a direct JNI callback,
     * replacing the current SystemProperties polling method.
     */
    private void onUibcPortReady(String phoneIp, int uibcPort) {
        Log.d(TAG, "[UIBC] Port negotiated from AmNuPlayer: " + phoneIp + ":" + uibcPort);
        UibcSocket.getInstance().connect(phoneIp, uibcPort);
    }

    private void startUibcPortPolling(final String phoneIp) {
        mUibcPolling = true;
        mUibcPhoneIp = phoneIp;
        clearUibcSessionProperties();
        mUibcPollingThread = new Thread(() -> {
            String lastSnapshot = "";
            Log.d(TAG, "[UIBC] Start polling UIBC properties for phone: " + phoneIp);
            while (mUibcPolling) {
                String cfg = SystemProperties.get(PROP_UIBC_CFG, "");
                String enabledStr = SystemProperties.get(PROP_UIBC_ENABLED, "");
                String snapshot = cfg + "|" + enabledStr;
                if (!snapshot.equals(lastSnapshot)) {
                    lastSnapshot = snapshot;
                    applyUibcNegotiation(phoneIp, cfg, enabledStr);
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
            }
            Log.d(TAG, "[UIBC] Port polling stopped.");
        });
        mUibcPollingThread.setDaemon(true);
        mUibcPollingThread.start();
    }

    private void applyUibcNegotiation(String phoneIp,
            String cfg,
            String enabledStr) {
        String[] uibcCfg = parseUibcCfg(cfg);
        String portStr = uibcCfg[0];
        String category = uibcCfg[1];
        String genericCaps = uibcCfg[2];
        String hidcCaps = uibcCfg[3];
        int port = 0;
        if (!portStr.isEmpty()) {
            try {
                port = Integer.parseInt(portStr.trim());
            } catch (NumberFormatException e) {
                Log.w(TAG, "[UIBC] Invalid port value: " + portStr);
            }
        }

        String normalizedCategory = category == null ? "" : category.trim();
        String normalizedHidcCaps = hidcCaps == null ? "" : hidcCaps.trim();
        String normalizedGenericCaps = genericCaps == null ? "" : genericCaps.trim();
        String normalizedEnabledStr = enabledStr == null ? "" : enabledStr.trim();
        boolean explicitHidc = normalizedCategory.contains(UIBC_CATEGORY_HIDC);
        boolean enabled = "1".equals(normalizedEnabledStr) || "true".equalsIgnoreCase(normalizedEnabledStr);
        // Compatibility fallback: Only switch to HIDC if the negotiated result is explicitly HIDC;
        // otherwise, continue to use the old logic and go with GENERIC.
        // For older devices without wfd_uibc_setting, as long as a port is provided,
        // default to allowing GENERIC packet sending.
        boolean effectiveEnabled = enabled;
        if (!explicitHidc && port > 0 && normalizedEnabledStr.isEmpty()) {
            effectiveEnabled = true;
        }

        boolean needReconnect = effectiveEnabled
                && port > 0
                && (port != mNegotiatedUibcPort
                || !normalizedCategory.equals(mUibcCategory)
                || !phoneIp.equals(mUibcPhoneIp)
                || effectiveEnabled != mUibcSessionEnabled);

        mUibcPhoneIp = phoneIp;
        mNegotiatedUibcPort = port;
        mUibcCategory = normalizedCategory;
        mUibcHidcCaps = normalizedHidcCaps;
        mUibcGenericCaps = normalizedGenericCaps;
        mUibcSessionEnabled = effectiveEnabled;

        Log.d(TAG, "[UIBC] session category=" + normalizedCategory
                + " enabled=" + enabled
                + " effectiveEnabled=" + effectiveEnabled
                + " explicitHidc=" + explicitHidc
                + " port=" + port
                + " genericCaps=" + normalizedGenericCaps
                + " hidcCaps=" + normalizedHidcCaps);

        if (explicitHidc) {
            if (normalizedHidcCaps.contains(UIBC_HIDC_MOUSE_USB)) {
                UibcSocket.getInstance().configureHidcMouse(effectiveEnabled);
            } else {
                Log.d(TAG, "[UIBC] explicit HIDC negotiated but Mouse/USB not declared,"
                        + "keep HIDC mode and stop Generic fallback");
                UibcSocket.getInstance().configureHidcMouse(false);
            }
        } else {
            UibcSocket.getInstance().configureGeneric(effectiveEnabled);
        }
        UibcSocket.getInstance().setUibcEnabled(explicitHidc
                ? (effectiveEnabled && normalizedHidcCaps.contains(UIBC_HIDC_MOUSE_USB))
                : effectiveEnabled);

        if (!effectiveEnabled) {
            Log.d(TAG, "[UIBC] applyUibcNegotiation return: session disabled by source/fallback");
            resetHidcMouseState();
            UibcSocket.getInstance().disconnect();
            return;
        }

        if (needReconnect) {
            onUibcPortReady(phoneIp, port);
        } else {
            Log.d(TAG, "[UIBC] applyUibcNegotiation no reconnect"
                    + " enabled=" + enabled
                    + " port=" + port
                    + " phoneIp=" + phoneIp);
        }
    }

    /**
     * UIBC configuration is passed across layers via a single property, formatted as follows:
     * <category>|<port>|<genericCaps>|<hidcCaps>
     *
     * For example:
     * HIDC|42831|Keyboard,Mouse|Keyboard/USB,Mouse/USB
     */
    private String[] parseUibcCfg(String cfg) {
        String[] parsed = new String[] { "", "", "", "" };
        if (cfg == null || cfg.isEmpty()) {
            return parsed;
        }

        String[] parts = cfg.split("\\|", -1);
        if (parts.length > 0) {
            parsed[1] = parts[0].trim();
        }
        if (parts.length > 1) {
            parsed[0] = parts[1].trim();
        }
        if (parts.length > 2) {
            parsed[2] = parts[2].trim();
        }
        if (parts.length > 3) {
            parsed[3] = parts[3].trim();
        }
        return parsed;
    }

    private void clearUibcSessionProperties() {
        try {
            Log.d(TAG, "clear Uibc Session Properties");
            Class<?> spClass = Class.forName("android.os.SystemProperties");
            Method setMethod = spClass.getMethod("set", String.class, String.class);
            setMethod.invoke(null, PROP_UIBC_CFG, "");
            setMethod.invoke(null, PROP_UIBC_ENABLED, "0");
        } catch (Exception e) {
            Log.w(TAG, "[UIBC] clear session properties failed", e);
        }
        mNegotiatedUibcPort = 0;
        mUibcCategory = "";
        mUibcHidcCaps = "";
        mUibcGenericCaps = "";
        mUibcSessionEnabled = false;
    }

    private boolean isUibcEnabled() {
        try {
            return SystemProperties.getBoolean(PROP_UIBC_USER_SUPPORT, true);
        } catch (Exception e) {
            return true;
        }
    }

    private boolean isHidcMouseMode() {
        return mUibcSessionEnabled
                && isExplicitHidcNegotiated()
                && mUibcHidcCaps.contains(UIBC_HIDC_MOUSE_USB);
    }

    private boolean isGenericUibcMode() {
        return mUibcSessionEnabled
                && !isExplicitHidcNegotiated();
    }

    private boolean isExplicitHidcNegotiated() {
        return mUibcCategory != null && mUibcCategory.contains(UIBC_CATEGORY_HIDC);
    }

    private boolean isMouseSource(MotionEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.isFromSource(InputDevice.SOURCE_TOUCHPAD);
    }

    private void resetHidcMouseState() {
        mHasLastMousePosition = false;
        mHidcMousePressed = false;
    }

    private int[] mapToVideoCoordinates(MotionEvent event) {
        if (mSurfaceView == null) {
            Log.d(TAG, "[UIBC] mapToVideoCoordinates return: mSurfaceView is null");
            return null;
        }

        int viewW = mSurfaceView.getWidth();
        int viewH = mSurfaceView.getHeight();

        // Only when you get the real video parameters can you make reliable coordinate conversions
        if (viewW <= 0 || viewH <= 0 || mVideoWidth <= 0 || mVideoHeight <= 0) {
            Log.d(TAG, "[UIBC] mapToVideoCoordinates return: invalid size"
                    + " view=" + viewW + "x" + viewH
                    + " video=" + mVideoWidth + "x" + mVideoHeight);
            return null;
        }

        float viewRatio = (float) viewW / viewH;
        float videoRatio = (float) mVideoWidth / mVideoHeight;
        float scale;
        float padX = 0;
        float padY = 0;

        if (viewRatio > videoRatio) {
            // Pillarboxing (black bars on left/right), scale by height
            scale = (float) viewH / mVideoHeight;
            padX = (viewW - mVideoWidth * scale) / 2f;
        } else {
            // Letterboxing (black bars on top/bottom), scale by width
            scale = (float) viewW / mVideoWidth;
            padY = (viewH - mVideoHeight * scale) / 2f;
        }

        // Remove padding offset, reverse the scaling, and map to the phone's actual video stream coordinate system
        int mappedX = (int) ((event.getX() - padX) / scale);
        int mappedY = (int) ((event.getY() - padY) / scale);
        // Strictly prevent out-of-bounds, forcefully clamp it within the [0, width - 1] range
        // to prevent out-of-bounds errors that cause crashes or disconnections during parsing on the phone side
        mappedX = Math.max(0, Math.min(mappedX, mVideoWidth - 1));
        mappedY = Math.max(0, Math.min(mappedY, mVideoHeight - 1));
        return new int[] { mappedX, mappedY };
    }

    private int clampMouseDelta(int delta) {
        return Math.max(-127, Math.min(127, delta));
    }

    private void sendHidcMouseDelta(int buttons, int dx, int dy) {
        if (dx == 0 && dy == 0) {
            UibcSocket.getInstance().sendHidcMouseRelative(buttons, 0, 0);
            return;
        }

        int remainX = dx;
        int remainY = dy;
        while (remainX != 0 || remainY != 0) {
            int stepX = clampMouseDelta(remainX);
            int stepY = clampMouseDelta(remainY);
            UibcSocket.getInstance().sendHidcMouseRelative(buttons, stepX, stepY);
            remainX -= stepX;
            remainY -= stepY;
        }
    }

    private int roundRelativeAxis(float value) {
        int rounded = Math.round(value);
        if (rounded == 0 && value != 0f) {
            return value > 0 ? 1 : -1;
        }
        return rounded;
    }

    private void updateHidcMouseAnchor(int mappedX, int mappedY) {
        mLastMouseX = mappedX;
        mLastMouseY = mappedY;
        mHasLastMousePosition = true;
    }

    private void moveHidcMouseTo(int mappedX, int mappedY, int buttons) {
        if (!mHasLastMousePosition) {
            updateHidcMouseAnchor(mappedX, mappedY);
            return;
        }

        int dx = mappedX - mLastMouseX;
        int dy = mappedY - mLastMouseY;
        if (dx != 0 || dy != 0) {
            sendHidcMouseDelta(buttons, dx, dy);
        }
        mLastMouseX = mappedX;
        mLastMouseY = mappedY;
    }

    /**
     * The essence of HIDC Mouse/USB is a "relative displacement mouse".
     * Prioritizes reading the original relative displacement carried in mouse events
     * to prevent the coordinates from changing after the TV local mouse reaches the edge.
     * Prevents the control points on the phone side from moving towards the edge.
     * When the system does not provide a relative displacement axis, it falls back to the
     * old "screen coordinate difference" algorithm.
     */
    private boolean moveHidcMouseByEvent(MotionEvent event, int buttons) {
        float relativeX = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X);
        float relativeY = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y);
        if (relativeX != 0f || relativeY != 0f) {
            int dx = roundRelativeAxis(relativeX);
            int dy = roundRelativeAxis(relativeY);
            Log.d(TAG, "[UIBC] HIDC mouse use relative axis"
                    + " dx=" + dx
                    + " dy=" + dy
                    + " buttons=" + buttons
                    + " action=" + event.getActionMasked());
            sendHidcMouseDelta(buttons, dx, dy);

            int[] mapped = mapToVideoCoordinates(event);
            if (mapped != null) {
                updateHidcMouseAnchor(mapped[0], mapped[1]);
            }
            return true;
        }

        int[] mapped = mapToVideoCoordinates(event);
        if (mapped == null) {
            Log.d(TAG, "[UIBC] moveHidcMouseByEvent return: no relative axis and mapped is null"
                    + " action=" + event.getActionMasked());
            return false;
        }

        Log.d(TAG, "[UIBC] HIDC mouse fallback to mapped delta"
                + " x=" + mapped[0]
                + " y=" + mapped[1]
                + " buttons=" + buttons
                + " action=" + event.getActionMasked());
        moveHidcMouseTo(mapped[0], mapped[1], buttons);
        return true;
    }

    private boolean handleHidcMouseDispatchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                int[] mapped = mapToVideoCoordinates(event);
                if (mapped == null) {
                    Log.d(TAG, "[UIBC] handleHidcMouseDispatchEvent return: down mapped is null");
                    return false;
                }
                updateHidcMouseAnchor(mapped[0], mapped[1]);
                UibcSocket.getInstance().sendHidcMouseButtons(true);
                mHidcMousePressed = true;
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                return moveHidcMouseByEvent(event, mHidcMousePressed ? 1 : 0);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                moveHidcMouseByEvent(event, mHidcMousePressed ? 1 : 0);
                UibcSocket.getInstance().sendHidcMouseButtons(false);
                mHidcMousePressed = false;
                return true;
            default:
                Log.d(TAG, "[UIBC] handleHidcMouseDispatchEvent return: unsupported action="
                        + event.getActionMasked());
                return false;
        }
    }

    private boolean handleHidcMouseGenericMotion(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_ENTER) {
            int[] mapped = mapToVideoCoordinates(event);
            if (mapped != null) {
                updateHidcMouseAnchor(mapped[0], mapped[1]);
            }
            return true;
        }

        if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_MOVE) {
            return moveHidcMouseByEvent(event, mHidcMousePressed ? 1 : 0);
        }

        Log.d(TAG, "[UIBC] handleHidcMouseGenericMotion fallback action=" + action);
        return action == MotionEvent.ACTION_SCROLL;
    }

    private class SurfaceCallback implements SurfaceHolder.Callback {
        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            // TODO Auto-generated method stub
            Log.v(TAG, "surfaceChanged");
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            Log.v(TAG, "surfaceCreated");
            if (mIP == null) {
                finishView();
                return;
            }
            if (mMiracastRunning == false && mEnterStandby == false) {
                startMiracast(mIP, mPort);
                strIP = getlocalip();
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            // TODO Auto-generated method stub
            Log.v(TAG, "surfaceDestroyed");
            if (mMiracastRunning)
                stopMiracast(true);
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (mMiracastRunning && isHidcMouseMode() && isMouseSource(event)) {
            if (handleHidcMouseDispatchEvent(event)) {
                return true;
            }
            Log.d(TAG, "[UIBC] dispatchTouchEvent HIDC mouse path not consumed"
                    + " action=" + event.getActionMasked());
        }

        if (mMiracastRunning && isGenericUibcMode()) {
            int action = event.getActionMasked();

            // Map Android MotionEvent action to WFD Generic Input Type ID (Table 15)
            int typeId = -1;
            if (action == MotionEvent.ACTION_DOWN) {
                typeId = UibcSocket.TYPE_TOUCH_DOWN;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                typeId = UibcSocket.TYPE_TOUCH_UP;
            } else if (action == MotionEvent.ACTION_MOVE) {
                typeId = UibcSocket.TYPE_TOUCH_MOVE;
            }

            if (typeId != -1) {
                // GENERIC behaves consistently with old logic:
                // first perform video coordinate mapping, then send touch event
                int[] mapped = mapToVideoCoordinates(event);
                if (mapped != null) {
                    UibcSocket.getInstance().sendTouch(typeId, mapped[0], mapped[1]);
                } else {
                    Log.d(TAG, "[UIBC] dispatchTouchEvent Generic path skipped: mapped is null"
                            + " action=" + action);
                }
            } else {
                Log.d(TAG, "[UIBC] dispatchTouchEvent Generic path skipped: unsupported action="
                        + action);
            }
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (mMiracastRunning && isHidcMouseMode() && isMouseSource(event)) {
            if (handleHidcMouseGenericMotion(event)) {
                return true;
            }
            Log.d(TAG, "[UIBC] onGenericMotionEvent HIDC mouse path not consumed"
                    + " action=" + event.getActionMasked());
        }
        return super.onGenericMotionEvent(event);
    }
}
