package dev.kualu.web.mcp;

import dev.kualu.llm.AgentTool;

/**
 * Lets the model offer a shell sandbox to a user who has none. It changes nothing: the chat
 * shows a card with a button for this call, and only the user can click it. Whoever has a
 * sandbox gets the shell tool instead of this one.
 */
final class OfferSandboxTool implements AgentTool {

    /** The frontend shows its card for calls with this name. */
    static final String NAME = "offer_shell_sandbox";

    private final SandboxDirectory sandboxes;
    private final String owner;

    OfferSandboxTool(SandboxDirectory sandboxes, String owner) {
        this.sandboxes = sandboxes;
        this.owner = owner;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "The user has no shell yet, but can turn on a private Linux sandbox with one (bash, Python, "
                + "Node.js, Java, git; files are kept). Call this when the task needs commands or code to be run, or "
                + "when the user asks about a shell. It shows the user a button to turn the sandbox on. "
                + "It does not run anything itself. Don't call it when you can answer well without a shell.";
    }

    @Override
    public String parametersJson() {
        return "{\"type\":\"object\",\"properties\":{}}";
    }

    @Override
    public String execute(String argumentsJson) {
        SandboxDirectory.Status status = sandboxes.status(owner);
        return switch (status.state()) {
            case ON -> "The sandbox is on. You get the shell with the user's next message, so ask them to continue.";
            case PENDING -> "The sandbox is being set up. You get the shell with the user's next message after that. "
                    + "Tell the user to continue once the card says it is ready.";
            case OFF -> status.full()
                    ? "Every sandbox is taken at the moment, so the user can't turn one on. Tell them, and help "
                            + "as far as you can without a shell."
                    : "The user now sees a button that turns the sandbox on. Tell them in one or two sentences "
                            + "what you would use it for, and that they can click the button and then continue. It is "
                            + "also in the settings, under \"Shell 沙箱\". You have no shell in this turn: don't "
                            + "call this again and don't pretend to have run anything.";
        };
    }
}
