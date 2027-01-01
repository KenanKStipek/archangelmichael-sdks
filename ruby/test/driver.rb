# frozen_string_literal: true

# Does with the SDK what cases/run.mjs says, line by line (cases/README.md).

require "pp"
require "yaml"
require_relative "../lib/archangelmichael"

$held = {}
$later = 0
$out = Mutex.new
memory = ArchangelMichael.module_eval { self::Memory rescue const_get(:Memory) }
memory.define_singleton_method(:now) { Time.now.to_i + $later }

def try
  yield
rescue StandardError => e
  "#{e.class} #{e.message}"
end

# What as_json of Rails gives for an object that it doesn't know.
def as_rails(x, deep = 9)
  case x
  when Hash then x.to_a.to_s
  when Array, String, Numeric, nil, true, false then x.inspect
  else
    return "..." if deep.zero?

    x.instance_variables.map { |name| "#{name}: #{as_rails(x.instance_variable_get(name), deep - 1)}" }.join(",")
  end
end

def printed(x)
  [x.inspect, x.to_s, x.pretty_inspect, JSON.generate(x), as_rails(x), try { YAML.dump(x) }, try { Marshal.dump(x) }]
    .map { |text| text.b.force_encoding("UTF-8").scrub }.join("\n")
end

def told(e)
  all = [printed(e), e.full_message, e.detailed_message, e.backtrace.join("\n"), e.cause.inspect].join("\n")
  return { other: true, printed: all } unless e.is_a?(ArchangelMichael::Error)

  { code: e.code, status: e.status, id: e.id, field: e.field, message: e.message, printed: all }
end

def or_error
  yield
rescue StandardError => e
  { error: told(e) }
end

def look(safe)
  { ok: safe.ok?, text: or_error { safe.text }, messages: or_error { safe.messages }, found: safe.found,
    attack: safe.attack?, known: safe.known, printed: printed(safe) }
end

# No JSON can hold half a character: it comes as U+E000.
def with_halves(x)
  case x
  when String then x.b.gsub("\u{e000}".b, "\xf0\x9f".b).force_encoding("UTF-8")
  when Array then x.map { |y| with_halves(y) }
  when Hash then x.transform_values { |y| with_halves(y) }
  else x
  end
end

def choices(o) = o.slice(:secrets, :links, :leave_names).transform_values { |x| x || false }

def stream(o, pieces, &) = $held[o[:on]].restore_stream(pieces, **choices(o), &)

# As one piece for each letter, and cut at every place into two and into three.
def cuts(letters)
  return enum_for(:cuts, letters) unless block_given?

  yield letters
  (1...letters.size).each do |i|
    yield [letters[0...i].join, letters[i..].join]
    ((i + 1)...letters.size).each { |j| yield [letters[0...i].join, letters[i...j].join, letters[j..].join] }
  end
end

ORDERS = {
  "begin" => lambda do |_|
    $held.clear
    $later = 0
  end,
  "client" => lambda do |o|
    am = $held[o[:as]] = ArchangelMichael::Client.new(**o.slice(:key, :url))
    { printed: printed(am) }
  end,
  "check" => lambda do |o|
    given = with_halves(o.key?(:messages) ? o[:messages] : o[:text])
    look($held[o[:as]] = $held[o[:on]].check(given, **o.slice(:known)))
  end,
  "look" => ->(o) { look($held[o[:on]]) },
  "restore" => ->(o) { $held[o[:on]].restore(o[:text], **choices(o)) },
  "restore_stream" => lambda do |o|
    read = 0
    pieces = Enumerator.new do |each|
      o[:pieces].each do |piece|
        read += 1
        each << piece
      end
    end
    out = []
    stream(o, pieces) { |piece| out << [read, piece] }
    out
  end,
  "restore_cuts" => lambda do |o|
    results = Hash.new(0)
    cuts(o[:text].chars) { |pieces| results[stream(o, pieces).to_a.join] += 1 }
    { results: results.keys, cuts: results.values.sum }
  end,
  "restore_tool" => ->(o) { $held[o[:on]].restore_tool(o[:text], **choices(o)) },
  "clock" => ->(o) { $later += o[:seconds] },
  "fill" => ->(o) { o[:chats].times { |i| $held[o[:on]].check("#{i} #{"x" * o[:letters]}") } && {} },
  "spoil" => lambda do |o|
    safe = $held[o[:on]]
    safe.messages[0][:content] = "spoilt"
    safe.messages << { role: "assistant", content: "spoilt" }
    try { safe.found[0]["names"][0] = "spoilt" }
    try { safe.found << { "names" => ["spoilt"] } }
    try { safe.known["values"]["EMAIL_1"] = "spoilt" }
    try { safe.known["values"]["EMAIL_1"] << "spoilt" }
  end
}.freeze

def obey(line)
  given = JSON.parse(line)
  o = given.transform_keys(&:to_sym)
  order = ORDERS[o[:do]]
  reply = order ? or_error { { got: order.call(o) || {} } } : { unknown: true }
  $out.synchronize { puts JSON.generate({ nr: o[:nr], **reply }) }
end

$stdout.sync = true
Thread.report_on_exception = true
# Each order in a thread of its own, as a web server does it. Lines end with \n alone.
$stdin.each_line("\n") { |line| Thread.new { obey(line) } }
