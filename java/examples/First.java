import app.archangelmichael.ArchangelMichael;

class First {
    public static void main(String[] args) {
        var am = new ArchangelMichael(); // reads ARCHANGEL_API_KEY

        var safe = am.check("Write to jane@example.com: her bread is ready.");
        // Your AI reads: Write to EMAIL_1: her bread is ready.
        var answer = Ai.ask(safe.messages());
        System.out.println(safe.restore(answer));
    }
}
