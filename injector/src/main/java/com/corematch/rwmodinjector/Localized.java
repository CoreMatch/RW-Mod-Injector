package com.corematch.rwmodinjector;

import java.util.Locale;

/** Small zh/en message table for Gyllir online UI and failure recovery. */
final class Localized {
    private Localized() {
    }

    static boolean chinese() {
        return Locale.getDefault().getLanguage().toLowerCase(Locale.ROOT).startsWith("zh");
    }

    static String message(String key, Object... args) {
        String value;
        switch (key) {
            case "invitation.display":
                value = chinese() ? "房间码：%s" : "Room code: %s";
                break;
            case "invitation.creating":
                value = chinese() ? "正在创建房间…" : "Creating your room...";
                break;
            case "invitation.private":
                value = chinese() ? "房间仅凭邀请码进入。" : "This room is invitation-only.";
                break;
            case "invitation.public":
                value = chinese() ? "房间已公开到大厅。" : "This room is listed in the lobby.";
                break;
            case "invitation.invalidName":
                value = chinese() ? "玩家名称不符合要求，请重命名后再试。" : "This player name is not accepted. Rename it and try again.";
                break;
            case "invitation.unavailable":
                value = chinese() ? "该邀请不可用，请重新选择或重试。" : "This invitation is unavailable. Choose again or retry.";
                break;
            case "invitation.incompatibleBuild":
                value = chinese() ? "游戏版本或连接方式与服务器不兼容。" : "This game build or transport is incompatible with the server.";
                break;
            case "invitation.full":
                value = chinese() ? "房间已满，请选择其他房间。" : "This room is full. Choose another room.";
                break;
            case "invitation.verificationFailed":
                value = chinese() ? "身份验证失败，请重新刷新列表并重试。" : "Verification failed. Refresh the list and try again.";
                break;
            case "invitation.recovery":
                value = chinese() ? "连接已中断，请重新刷新列表后再试。" : "The connection ended. Refresh the list and try again.";
                break;
            default:
                value = key;
                break;
        }
        if (args == null || args.length == 0) {
            return value;
        }
        try {
            return String.format(value, args);
        } catch (RuntimeException ignored) {
            return value;
        }
    }
}
