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

package com.droidlogic.miracast.uibc;

import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WFD UIBC (User Input Back Channel) TCP Client.
 * Strictly implemented according to "Wi-Fi Display Technical Specification v2.1" Section 4.11.
 *
 * -------------------------------------------------------------------------
 * Full TCP Payload Structure (Single Touch, 14 bytes in total):
 *
 * ┌─────────────────────────────────────────────────────────────────────┐
 * │ Common Packet Header — Figure 20, 4 bytes                           │
 * │  Byte 0:   [Version:3=000][T:1=0][Reserved:4=0000]                 │
 * │  Byte 1:   [Reserved:4=0000][InputCategory:4=0000] (Generic=0)     │
 * │  Byte 2-3: Length = Total payload bytes (Big-Endian), must be even │
 * ├─────────────────────────────────────────────────────────────────────┤
 * │ Generic Input Body Header — Table 14, 3 bytes                       │
 * │  Byte 4:   Generic Input Type ID (Table 15)                        │
 * │              0 = Touch Down / Left Mouse Down                       │
 * │              1 = Touch Up   / Left Mouse Up                         │
 * │              2 = Touch Move / Mouse Move                            │
 * │  Byte 5-6: Length of following Describe field in octets = 0x0006   │
 * ├─────────────────────────────────────────────────────────────────────┤
 * │ Describe: Single Touch — Table 16 / Table 17, 6 bytes               │
 * │  Byte 7:   Number of pointers N = 0x01                              │
 * │  Byte 8:   Pointer ID = 0x00                                        │
 * │  Byte 9-10:  X coordinate, 16-bit Big-Endian, unit: video pixels   │
 * │  Byte 11-12: Y coordinate, 16-bit Big-Endian, unit: video pixels   │
 * ├─────────────────────────────────────────────────────────────────────┤
 * │ Alignment Padding — Section 4.11.1, 1 byte                          │
 * │  Byte 13:  0x00 (padding, makes Length even for 16-bit alignment)  │
 * └─────────────────────────────────────────────────────────────────────┘
 *
 * -------------------------------------------------------------------------
 * UIBC Establishment Flow (Section 4.11.2 / Figure 21):
 *  M3 (Sink → Source RTSP GET_PARAMETER Response):
 *    wfd_uibc_capability: input_category_list = GENERIC;
 *                         generic_cap_list = Mouse, SingleTouch;
 *                         hidc_cap_list = none; port = none
 *    -- Note: port=none, the port is specified by the Source in M4 --
 *
 *  M4 (Source → Sink RTSP SET_PARAMETER):
 *    wfd_uibc_capability: input_category_list = GENERIC;
 *                         generic_cap_list = Mouse, SingleTouch;
 *                         hidc_cap_list = none; port = 1000
 *    wfd_uibc_setting: enable
 *    -- AmNuPlayer C++ parses this message, extracts the port, and writes it to SystemProperties --
 *
 *  TCP Connection: Sink (this class) actively connects to the Source (phone) port.
 *  A single TCP connection is maintained for the entire Session (Section 4.11.2).
 * -------------------------------------------------------------------------
 */
public class UibcSocket {

    private static final String TAG = "UibcSocket";

    // ---- WFD Generic Input Type ID（Table 15）----
    /** Left Mouse Down / Touch Down */
    public static final int TYPE_TOUCH_DOWN = 0;
    /** Left Mouse Up   / Touch Up   */
    public static final int TYPE_TOUCH_UP   = 1;
    /** Mouse Move      / Touch Move */
    public static final int TYPE_TOUCH_MOVE = 2;

    // Input Category（Table 13）
    private static final int INPUT_CATEGORY_GENERIC = 0;
    private static final int INPUT_CATEGORY_HIDC = 1;

    // HIDC message fields（Table 22/23/24）
    private static final int HID_INPUT_PATH_USB = 1;
    private static final int HID_TYPE_KEYBOARD = 0;
    private static final int HID_TYPE_MOUSE = 1;
    private static final int HID_USAGE_INPUT_REPORT = 0;

    // Standard USB boot mouse report: buttons(1) + dx(1) + dy(1)
    private static final int USB_MOUSE_REPORT_LEN = 3;
    private static final int USB_MOUSE_BUTTON_PRIMARY = 0x01;

    /**
     * Total length of single-touch TCP payload.
     *
     * Calculation:
     *   Header(4) + TypeID(1) + DescribeLen(2) + N(1) + PtrID(1) + X(2) + Y(2) = 13
     *   + Padding(1) = 14  <- Must be even (Section 4.11.1: 16-bit alignment)
     */
    private static final int PAYLOAD_LEN = 14; // 0x000E

    private static UibcSocket sInstance;

    private Socket       mSocket;
    private OutputStream mOut;
    private volatile boolean mIsConnected = false;
    private String mIp;
    private int    mPort;
    private volatile int mInputCategory = INPUT_CATEGORY_GENERIC;
    private volatile boolean mUibcEnabled = true;
    private volatile int mHidInputPath = HID_INPUT_PATH_USB;
    private volatile int mHidType = HID_TYPE_MOUSE;

    private ExecutorService mExecutor = Executors.newSingleThreadExecutor();

    private UibcSocket() {}

    public static synchronized UibcSocket getInstance() {
        if (sInstance == null) {
            sInstance = new UibcSocket();
        }
        return sInstance;
    }

    public synchronized void configureGeneric(boolean enabled) {
        mInputCategory = INPUT_CATEGORY_GENERIC;
        mUibcEnabled = enabled;
        Log.d(TAG, "[UIBC] configureGeneric enabled=" + enabled);
    }

    public synchronized void configureHidcMouse(boolean enabled) {
        mInputCategory = INPUT_CATEGORY_HIDC;
        mUibcEnabled = enabled;
        mHidInputPath = HID_INPUT_PATH_USB;
        mHidType = HID_TYPE_MOUSE;
        Log.d(TAG, "[UIBC] configureHidcMouse enabled=" + enabled);
    }

    public synchronized void setUibcEnabled(boolean enabled) {
        mUibcEnabled = enabled;
        Log.d(TAG, "[UIBC] setUibcEnabled=" + enabled);
    }

    /**
     * Initiate a TCP connection to the phone (WFD Source) (executed asynchronously).
     * ip and port are extracted from the wfd_uibc_capability port in M4 SET_PARAMETER
     * by AmNuPlayer C++ and passed here via SystemProperties.
     */
    public synchronized void connect(String ip, int port) {
        Log.d(TAG, "[UIBC] connect ip: " + ip + " port: " + port + " mIsConnected: " + mIsConnected);
        if (mIsConnected) {
            disconnect();
        }
        mIp   = ip;
        mPort = port;
        new Thread(() -> {
            try {
                Log.d(TAG, "[UIBC] Connecting to Source " + ip + ":" + port);
                Socket s = new Socket(ip, port);
                synchronized (UibcSocket.this) {
                    mSocket      = s;
                    mOut         = s.getOutputStream();
                    mIsConnected = true;
                }
                Log.d(TAG, "[UIBC] TCP connected, ready to send input events.");
            } catch (IOException e) {
                Log.e(TAG, "[UIBC] Connect failed: " + e.getMessage());
            }
        }).start();
    }

    public synchronized void disconnect() {
        mIsConnected = false;
        if (mOut != null) {
            try { mOut.close(); } catch (IOException ignored) {}
            mOut = null;
        }
        if (mSocket != null) {
            try { mSocket.close(); } catch (IOException ignored) {}
            mSocket = null;
        }
        Log.d(TAG, "[UIBC] Disconnected.");
    }

    /**
     * Send single-touch Generic touch/mouse event (Section 4.11.3.1).
     *
     * Coordinate system description (Table 16/17):
     *   Coordinates are based on the video stream resolution space, with origin (0,0) at the top-left corner.
     *   If the video resolution is 1920x1080, then X in [0,1919], Y in [0,1079].
     *   When SinkActivity plays in full screen, the Surface pixel coordinates are the video stream coordinates.
     *
     * @param typeId Input Type ID (TYPE_TOUCH_DOWN / UP / MOVE, from Table 15)
     * @param x      X coordinate (in video stream resolution space, 0 ~ videoWidth-1)
     * @param y      Y coordinate (in video stream resolution space, 0 ~ videoHeight-1)
     */
    public void sendTouch(int typeId, int x, int y) {
        synchronized (this) {
            if (mInputCategory != INPUT_CATEGORY_GENERIC || !mUibcEnabled) {
                Log.d(TAG, "[UIBC] sendTouch skipped"
                        + " typeId=" + typeId
                        + " x=" + x
                        + " y=" + y
                        + " category=" + mInputCategory
                        + " enabled=" + mUibcEnabled);
                return;
            }
        }

        sendPacket(buildGenericTouchPacket(typeId, x, y), "generic-touch");
    }

    public void sendHidcMouseButtons(boolean pressed) {
        sendHidcMouseReport(pressed ? USB_MOUSE_BUTTON_PRIMARY : 0, 0, 0);
    }

    public void sendHidcMouseRelative(int buttons, int dx, int dy) {
        sendHidcMouseReport(buttons & USB_MOUSE_BUTTON_PRIMARY, dx, dy);
    }

    private void sendHidcMouseReport(int buttons, int dx, int dy) {
        synchronized (this) {
            if (mInputCategory != INPUT_CATEGORY_HIDC
                    || !mUibcEnabled
                    || mHidInputPath != HID_INPUT_PATH_USB
                    || mHidType != HID_TYPE_MOUSE) {
                Log.d(TAG, "[UIBC] sendHidcMouseReport skipped"
                        + " buttons=" + buttons
                        + " dx=" + dx
                        + " dy=" + dy
                        + " category=" + mInputCategory
                        + " enabled=" + mUibcEnabled
                        + " hidPath=" + mHidInputPath
                        + " hidType=" + mHidType);
                return;
            }
        }

        byte[] report = buildUsbMouseReport(buttons, dx, dy);
        byte[] packet = buildHidcPacket(
                HID_INPUT_PATH_USB,
                HID_TYPE_MOUSE,
                HID_USAGE_INPUT_REPORT,
                report);
        sendPacket(packet, "hidc-mouse");
    }

    private byte[] buildGenericTouchPacket(int typeId, int x, int y) {
        // =====================================================================
        // Build UIBC TCP Payload (14 bytes, 16-bit aligned, standard format for most Android devices)
        // =====================================================================
        byte[] body = new byte[PAYLOAD_LEN - 4];

        // ── Generic Input Body Header (Table 14) ──────────────────────────────
        // Byte 4: Generic Input Type ID (0:Down, 1:Up, 2:Move)
        body[0] = (byte) typeId;
        // Byte 5-6: Describe length = 6 bytes (N:1 + PtrID:1 + X:2 + Y:2)
        body[1] = 0x00;
        body[2] = 0x06;

        // ── Describe: (Multi/Single-touch structure compatible with most solutions, 6 bytes) ──
        // Byte 7: Number of pointers N = 1
        body[3] = 0x01;
        // Byte 8: Pointer ID = 0 (ID of the first touch point)
        body[4] = 0x00;
        // Byte 9-10: X coordinate, 16-bit Big-Endian
        body[5] = (byte) ((x >> 8) & 0xFF);
        body[6] = (byte) (x & 0xFF);
        // Byte 11-12: Y coordinate, 16-bit Big-Endian
        body[7] = (byte) ((y >> 8) & 0xFF);
        body[8] = (byte) (y & 0xFF);

        return buildPacket(INPUT_CATEGORY_GENERIC, body);
    }

    private byte[] buildHidcPacket(int hidInputPath, int hidType, int usage, byte[] hidcValue) {
        // HIDC Input Body（Table 22）：
        // HID Input Path(1) + HID Type(1) + Usage(1) + Length(2) + HIDC value(variable)
        byte[] body = new byte[5 + hidcValue.length];
        // Byte 4: HID Input Path
        // Fixed to use USB here, meaning the subsequent HIDC value is interpreted according to USB HID spec
        body[0] = (byte) hidInputPath;
        // Byte 5: HID Type
        // Currently only Mouse is implemented in the first version, so it's fixed to Mouse here
        body[1] = (byte) hidType;
        // Byte 6: Usage
        // 0 = HID input report, 1 = HID report descriptor
        // Currently sending mouse input report in the first version, not sending descriptor
        body[2] = (byte) usage;
        // Byte 7-8: Length of HIDC value (Big-Endian)
        body[3] = (byte) ((hidcValue.length >> 8) & 0xFF);
        body[4] = (byte) (hidcValue.length & 0xFF);
        // Byte 9...: HIDC value, essentially a USB HID input report
        System.arraycopy(hidcValue, 0, body, 5, hidcValue.length);
        return buildPacket(INPUT_CATEGORY_HIDC, body);
    }

    private byte[] buildUsbMouseReport(int buttons, int dx, int dy) {
        // Standard USB Boot Mouse input report (3 bytes):
        // Byte 0: Buttons, bit0=Left click
        // Byte 1: X relative displacement, 8-bit signed
        // Byte 2: Y relative displacement, 8-bit signed
        //
        // Note: This is "relative mouse movement" rather than "absolute coordinate touch".
        // Therefore, SinkActivity will first map coordinates on the TV to video coordinates,
        // then calculate the dx/dy between two consecutive events.
        byte[] report = new byte[USB_MOUSE_REPORT_LEN];
        // Currently only using the primary button (left click) bit, other button bits are reserved as 0
        report[0] = (byte) (buttons & USB_MOUSE_BUTTON_PRIMARY);
        // Displacement fields of USB boot mouse are signed 8-bit, clamp them if they exceed the range
        report[1] = (byte) clampToSignedByte(dx);
        report[2] = (byte) clampToSignedByte(dy);
        return report;
    }

    private byte[] buildPacket(int inputCategory, byte[] body) {
        int totalLen = 4 + body.length;
        if ((totalLen & 0x01) != 0) {
            // ── Alignment Padding (Section 4.11.1) ──────────────────────────────
            // If the length is odd, automatically pad with 1 byte to make the total length even,
            // satisfying the 16-bit alignment requirement
            totalLen++;
        }

        byte[] packet = new byte[totalLen];
        // ── Common Packet Header (Figure 20, 4 bytes) ──────────────────────────────────
        // Byte 0: [Version:3=000][T:1=0(No timestamp)][Reserved:4=0000]
        packet[0] = 0x00;
        // Byte 1: [Reserved:4=0000][InputCategory:4=xxxx]
        packet[1] = (byte) (inputCategory & 0x0F);
        // Byte 2-3: Total TCP payload length (including padding)
        packet[2] = (byte) ((totalLen >> 8) & 0xFF);
        packet[3] = (byte) (totalLen & 0xFF);
        System.arraycopy(body, 0, packet, 4, body.length);
        return packet;
    }

    private int clampToSignedByte(int value) {
        return Math.max(-127, Math.min(127, value));
    }

    private void sendPacket(byte[] packet, String tag) {
        final OutputStream out;
        synchronized (this) {
            Log.i(TAG, "[UIBC] sendPacket tag=" + tag
                    + " category=" + mInputCategory
                    + " enabled=" + mUibcEnabled
                    + " connected=" + mIsConnected);
            if (!mUibcEnabled || !mIsConnected || mOut == null) {
                Log.i(TAG, "[UIBC] sendPacket skipped tag=" + tag
                        + " enabled=" + mUibcEnabled
                        + " connected=" + mIsConnected
                        + " outNull=" + (mOut == null));
                return;
            }
            out = mOut;
        }

        mExecutor.execute(() -> {
            try {
                out.write(packet);
                out.flush();
            } catch (IOException e) {
                Log.e(TAG, "[UIBC] Send failed, disconnecting", e);
                disconnect();
                if (mIp != null && mPort > 0) {
                    connect(mIp, mPort); // Auto-reconnect
                }
            }
        });
    }
}
