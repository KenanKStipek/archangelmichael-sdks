# frozen_string_literal: true

# What only this language can get wrong. Everything else is in cases. Run: ruby -w test/own_test.rb

require "minitest/autorun"
require "openssl"
require "socket"
require_relative "../lib/archangelmichael"

class OwnTest < Minitest::Test
  # Gives every text back. `came`: the port of each connection, and what was asked. `wait`: called before it answers.
  class Service
    attr_reader :came, :url
    attr_accessor :wait, :twice

    def initialize(tls = nil)
      @server = TCPServer.new("127.0.0.1", 0)
      @url = "#{tls ? "https://localhost" : "http://127.0.0.1"}:#{@server.addr[1]}"
      @server = OpenSSL::SSL::SSLServer.new(@server, tls) if tls
      @came = Thread::Queue.new
      Thread.new { loop { Thread.new(@server.accept) { |socket| serve(socket) } } }
    end

    def serve(socket)
      while (first = socket.gets)
        return @came << first unless first.start_with?("POST /v1/check ")

        length = nonce = nil
        while (line = socket.gets) != "\r\n"
          nonce = line.split(":", 2).last.strip if line.match?(/\Acheck-nonce:/i)
          length = line[/\Acontent-length: (\d+)/i, 1].to_i if line.match?(/\Acontent-length:/i)
        end
        asked = JSON.parse(socket.read(length))
        @came << [socket.peeraddr[1], asked]
        wait&.call(asked)
        nothing = { found: [], attack: false, secrets: [], not_in_answers: [], not_in_tools: [], not_in_links: [] }
        known = asked["known"] || { values: {}, state: "" }
        answer = JSON.generate({ id: "chk_1", ok: true, messages: asked["messages"], known:, **nothing })
        socket.write("HTTP/1.1 200 OK\r\nCheck-Nonce: #{nonce}\r\nContent-Length: #{answer.bytesize}\r\n\r\n#{answer}")
        socket.write("HTTP/1.1 200 OK\r\nCheck-Nonce: #{nonce}\r\nContent-Length: #{answer.bytesize}\r\n\r\n#{answer}") if twice
      end
    rescue SystemCallError, IOError
      nil
    ensure
      socket.close
    end

    def ports = Array.new(came.size) { came.pop[0] }
  end

  KNOWN = { "values" => { "EMAIL_1" => "jané@example.com" }, "state" => "" }.freeze

  def setup
    @service = Service.new
    @am = ArchangelMichael::Client.new(key: "am_test_#{rand(10**9)}", url: @service.url)
  end

  def error(code, field = "")
    e = assert_raises(ArchangelMichael::Error) { yield }
    assert_equal [code, field], [e.code, e.field]
    e
  end

  # Runs it in a fork, which a test's own at_exit must not end.
  def in_a_fork
    from, to = IO.pipe
    child = fork do
      to.write(Marshal.dump(yield))
      to.close
      exit!(0)
    end
    to.close
    Marshal.load(from.read).tap { Process.wait(child) }
  end

  def test_a_fork_shares_no_connection
    @am.check("before")
    in_a_fork { @am.check("in the child").text }
    @am.check("after")
    before, child, after = @service.ports
    assert_equal before, after
    refute_equal before, child
  end

  def test_a_fork_while_another_thread_is_in_the_memory_and_in_a_chat
    safe = @am.check("Hello")
    lock = ArchangelMichael.send(:const_get, :Memory).instance_variable_get(:@lock)
    held = Thread::Queue.new
    thread = Thread.new { lock.synchronize { held << true && sleep } }
    held.pop
    assert_equal "Hi", in_a_fork { @am.check("Hi").text }
    assert_equal "Hi", in_a_fork { safe.check("Hi").text }
  ensure
    thread&.kill&.join
  end

  # A web server or Sidekiq ends a thread where it stands. The next check must not read the answer to the last one.
  def test_a_check_that_is_ended_from_outside
    @service.wait = ->(asked) { sleep 0.3 if asked["messages"][0]["content"] == "slow" }
    safe = @am.check("first")
    assert_raises(Timeout::Error) { Timeout.timeout(0.1) { @am.check("slow") } }
    assert_equal "next", @am.check("next").text
    thread = Thread.new { safe.check("slow") }
    sleep 0.1
    thread.kill.join
    assert_equal "and the next", safe.check("and the next").text
  end

  # The nonce alone would make it an error. A look at the connection spares that one.
  def test_an_answer_that_comes_twice_costs_nobody_theirs
    @service.twice = true
    %w[a b c].each do |text|
      assert_equal text, @am.check(text).text
      sleep 0.05
    end
    assert_equal 3, @service.ports.uniq.size
  end

  def test_many_threads
    wrong = Thread::Queue.new
    Array.new(20) do |n|
      Thread.new do
        value = "value #{n}"
        first = @am.check(value, known: { "values" => { "EMAIL_1" => value }, "state" => "" })
        two = Array.new(2) { |i| Thread.new { 10.times { |t| wrong << t if first.check("#{n} #{i} #{t}").text != "#{n} #{i} #{t}" } } }
        100.times { wrong << value if first.restore("EMAIL_1") != value }
        two.each(&:join)
      end
    end.each(&:join)
    assert_equal 0, wrong.size
  end

  def test_a_list_that_changes_while_the_check_is_under_way
    @service.wait = ->(_) { sleep 0.2 }
    chat = [{ role: "user", content: +"Hello" }]
    check = Thread.new { @am.check(chat) }
    @service.came.pop
    chat[0][:content] << " and more"
    chat << { role: "user", content: "nor this" }
    assert_equal [{ role: "user", content: "Hello" }], check.value.messages
  end

  def test_texts_in_other_encodings
    ["Grüße", "Grüße".b, "Grüße".encode("ISO-8859-1"), "Grüße".encode("UTF-16LE")].each do |text|
      safe = @am.check(text, known: KNOWN)
      assert_equal "Grüße", safe.text
      back = safe.restore("#{text.encode("UTF-8", "UTF-8")} EMAIL_1") if text.encoding == Encoding::UTF_8
      assert_equal "Grüße jané@example.com", back if back
    end
    safe = @am.check("Hello", known: KNOWN)
    assert_equal "é jané@example.com", safe.restore("é EMAIL_1".b)
    assert_equal "é jané@example.com", safe.restore("é EMAIL_1".encode("ISO-8859-1"))
    assert_equal "\"é jané@example.com\"", safe.restore_tool("\"é EMAIL_1\"".b)
    pieces = safe.restore_stream("é EMAIL_1 é".b.chars).to_a # as a socket gives them
    assert_equal "é jané@example.com é", pieces.join
    assert_equal [Encoding::UTF_8], pieces.map(&:encoding).uniq
  end

  def test_keys_and_roles_as_symbols_or_texts
    [[{ role: :user, content: "Hi" }], [{ "role" => "user", "content" => "Hi", "name" => nil }]].each do |messages|
      assert_equal [{ role: "user", content: "Hi" }], @am.check(messages).messages
    end
    symbols = JSON.parse(JSON.generate(KNOWN), symbolize_names: true)
    assert_equal KNOWN, @am.check("Hi", known: symbols).known
    error("invalid_request", "known") { @am.check("Hi", known: JSON.generate(KNOWN)) }
    error("invalid_request", "messages") { @am.check({ role: "user", content: "Hi" }) }
  end

  def test_the_error_is_tied_to_nothing
    nowhere = ArchangelMichael::Client.new(key: "k", url: "http://127.0.0.1:1")
    assert_nil error("no_connection") { nowhere.check("Hello") }.cause
    safe = @am.check("Hello")
    assert_nil error("not_json") { safe.restore_tool("{jane@example.com}") }.cause
    loop = {}
    loop["values"] = loop
    assert_nil error("invalid_request", "known") { @am.check("Hello", known: loop) }.cause
  end

  # What Sentry does with each error: it takes the variables of the place that raises.
  def test_no_text_stands_where_the_error_is_raised
    seen = []
    trace = TracePoint.new(:raise) do |t|
      seen << t.binding.local_variables.map { |v| t.binding.local_variable_get(v).inspect } if t.raised_exception.is_a?(ArchangelMichael::Error)
    end
    safe = @am.check("Hello", known: KNOWN)
    trace.enable do
      error("no_connection") { ArchangelMichael::Client.new(key: "CANARY", url: "http://127.0.0.1:1").check("CANARY") }
      error("not_json") { safe.restore_tool("CANARY") }
      error("invalid_request", "messages[0].content") { @am.check([{ role: "user", content: ["CANARY"] }]) }
    end
    assert_equal 3, seen.size
    refute_match(/CANARY|example/, seen.join)
  end

  def test_nothing_is_written
    out, err = capture_subprocess_io do
      safe = @am.check("Hello", known: KNOWN)
      assert_equal '{"a":"jané@example.com","a":2}', safe.restore_tool('{"a":"EMAIL_1","a":2}')
    end
    assert_equal ["", ""], [out, err]
  end

  def test_long_and_deep_texts
    safe = @am.check("Hello", known: KNOWN)
    word = "a" * 5_000_000
    assert_equal "#{word} jané@example.com", safe.restore("#{word} EMAIL_1")
    assert_equal "é#{word} jané@example.com", safe.restore_stream(["é#{word} EMAIL_1"]).to_a.join
    escapes = "\\\\\\n" * 1_000_000
    assert_equal "[\"#{escapes}\",\"jané@example.com\"]", safe.restore_tool("[\"#{escapes}\",\"EMAIL_1\"]")
    deep = ->(text) { "#{"[" * 900}\"#{text}\"#{"]" * 900}" }
    assert_equal deep.("jané@example.com"), Thread.new { safe.restore(deep.("EMAIL_1")) }.value
  end

  # Processor time, not the clock. It was 19 s when each message went through all of `found`; 1 s is usual.
  def test_the_cost_of_many_places
    count = 1000
    each = 130
    messages = Array.new(count) { { "role" => "user", "content" => "a@b.example " * each } }
    found = Array.new(count * each) do |n|
      { "message" => n / each, "start" => n % each * 12, "end" => (n % each * 12) + 11, "names" => ["x"], "text" => "EMAIL_1" }
    end
    came = messages.map { |m| m.merge("content" => "EMAIL_1 " * each) }
    read = { "messages" => came, "found" => found, "known" => { "values" => { "EMAIL_1" => "a@b.example" } } }
    service = ArchangelMichael.send(:const_get, :Service).new("http://localhost", "k")
    start = Process.clock_gettime(Process::CLOCK_PROCESS_CPUTIME_ID)
    assert service.send(:true?, read, messages.map { |m| m.transform_keys(&:to_sym) })
    assert_operator Process.clock_gettime(Process::CLOCK_PROCESS_CPUTIME_ID) - start, :<, 8
  end

  def test_a_stream_that_breaks
    safe = @am.check("Hello", known: KNOWN)
    pieces = Enumerator.new do |each|
      each << "Hi EMAIL_1, EMA"
      raise IOError, "the AI is gone"
    end
    all = +""
    assert_raises(IOError) { safe.restore_stream(pieces) { |piece| all << piece } }
    assert_equal "Hi jané@example.com, ", all
    assert_equal "Hi jané@example.com, ", safe.restore_stream(pieces).next
  end

  # TLS 1.3 sends something of its own behind the greeting. It must not look like an answer that nobody asked for.
  def test_over_tls_a_connection_is_used_again
    key = OpenSSL::PKey::RSA.new(2048)
    cert = OpenSSL::X509::Certificate.new
    cert.version = 2
    cert.serial = 1
    cert.subject = cert.issuer = OpenSSL::X509::Name.parse("/CN=localhost")
    cert.public_key = key.public_key
    cert.not_before = Time.now - 60
    cert.not_after = Time.now + 3600
    extensions = OpenSSL::X509::ExtensionFactory.new(cert, cert)
    cert.add_extension(extensions.create_extension("basicConstraints", "CA:TRUE"))
    cert.add_extension(extensions.create_extension("subjectAltName", "DNS:localhost"))
    cert.sign(key, OpenSSL::Digest.new("SHA256"))
    tls = OpenSSL::SSL::SSLContext.new
    tls.cert = cert
    tls.key = key
    OpenSSL::SSL::SSLContext::DEFAULT_CERT_STORE.add_cert(cert)
    service = Service.new(tls)
    am = ArchangelMichael::Client.new(key: "k", url: service.url)
    %w[a b c].each do |text|
      assert_equal text, am.check(text).text
      sleep 0.05
    end
    assert_equal 1, service.ports.uniq.size
  end

  def test_the_proxy_of_the_computer_is_used_and_learns_nothing
    before = ENV.to_h
    ENV.update("https_proxy" => @service.url, "http_proxy" => "http://127.0.0.1:1")
    out = ArchangelMichael::Client.new(key: "am_test_CANARY", url: "https://api.example.com")
    error("no_connection") { out.check("Hello") }
    assert_match(/\ACONNECT api\.example\.com:443/, @service.came.pop)
    assert_equal "Hello", @am.check("Hello").text # this computer needs none
  ensure
    ENV.replace(before)
  end
end
