package app.archangelmichael;

/** What goes in only when the program asks for it. */
public enum Also {
    /** In a tool's input: all secrets. In an answer: those that came from somewhere else than your user, as your own keys. */
    SECRETS,

    /**
     * In an answer: values into web addresses that they never stood in. Don't load pictures from an answer, with or
     * without this: a picture's address can carry a value away, and names that stay names only make it harder.
     */
    LINKS
}
