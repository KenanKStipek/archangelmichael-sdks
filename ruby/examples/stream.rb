require "archangelmichael"
require_relative "ask"

am = ArchangelMichael::Client.new

safe = am.check("Is jane@example.com right?")
safe.restore_stream(ask_in_pieces(safe.messages)) do |piece|
  print piece
  $stdout.flush
end
puts
