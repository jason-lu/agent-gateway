package dev.kualu.web.permission;

/** The way to the user while a turn runs. Both methods throw when the client is gone. */
public interface PermissionChannel {

    void prompt(PermissionPrompt prompt);

    /** Sent regularly while waiting, to notice a client that has left. */
    void keepAlive();
}
