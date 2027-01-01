from archangelmichael import ArchangelMichael
from ask import ask

am = ArchangelMichael()  # reads ARCHANGEL_API_KEY

safe = am.check("Write to jane@example.com: her bread is ready.")
# Your AI reads: Write to EMAIL_1: her bread is ready.
answer = ask(safe.messages)
print(safe.restore(answer))
