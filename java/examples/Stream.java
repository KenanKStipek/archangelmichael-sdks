import app.archangelmichael.ArchangelMichael;

class Stream {
    public static void main(String[] args) {
        var am = new ArchangelMichael();

        var safe = am.check("Is jane@example.com right?");
        try (var pieces = safe.restoreStream(Ai.askInPieces(safe.messages()))) {
            pieces.forEach(System.out::print);
        }
        System.out.println();
    }
}
