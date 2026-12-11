package com.kx.voicehook.core;

import android.app.Activity;

/**
 * 当前聊天会话。
 */
public final class ChatSession {

    public final Activity activity;
    public final String talker;
    public final int chatType;
    public final AppConfig app;
    /** talker 是从哪读到的：intent.Chat_User / activity.mChattingUIComponent.talker / fragment args … */
    public final String talkerSource;

    public ChatSession(Activity activity, String talker, int chatType, AppConfig app) {
        this(activity, talker, chatType, app, "");
    }

    public ChatSession(Activity activity, String talker, int chatType, AppConfig app, String talkerSource) {
        this.activity = activity;
        this.talker = talker == null ? "" : talker;
        this.chatType = chatType;
        this.app = app;
        this.talkerSource = talkerSource == null ? "" : talkerSource;
    }

    public boolean isReady() {
        return activity != null && talker != null && !talker.isEmpty() && app != null;
    }
}
