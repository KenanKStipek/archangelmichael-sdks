from archangelmichael import ArchangelMichael
from ask import ask_in_pieces

am = ArchangelMichael()

safe = am.check("Is jane@example.com right?")
for piece in safe.restore_stream(ask_in_pieces(safe.messages)):
    print(piece, end="", flush=True)
print()
