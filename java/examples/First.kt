import app.archangelmichael.ArchangelMichael

fun main() {
    val am = ArchangelMichael() // reads ARCHANGEL_API_KEY

    val safe = am.check("Write to jane@example.com: her bread is ready.")
    // Your AI reads: Write to EMAIL_1: her bread is ready.
    val answer = Ai.ask(safe.messages())
    println(safe.restore(answer))
}
