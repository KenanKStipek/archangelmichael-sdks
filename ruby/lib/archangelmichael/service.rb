# frozen_string_literal: true

require "json"
require "io/wait"
require "net/http"
require "securerandom"
require "timeout"
require "uri"

module ArchangelMichael
  # Connections that wait for the next check, for the whole process.
  module Idle # :nodoc: all
    MOST = 32

    @lock = Mutex.new
    @kept = Hash.new { |all, address| all[address] = [] }
    @process = Process.pid

    class << self
      # One on which nothing waits: that would be the answer to another question, or the end.
      def take(address)
        while (connection = locked { @kept[address].pop })
          return connection if quiet?(connection)

          connection.finish
        end
      end

      def keep(address, connection)
        locked { @kept[address].size < MOST && @kept[address].push(connection) } || connection.finish
      end

      def take_all(address) = locked { @kept.delete(address) || [] }

      private

      # Net::HTTP has no word for it. If a later one keeps its socket elsewhere, no connection is used twice.
      def quiet?(connection)
        socket = connection.instance_variable_get(:@socket)
        left = socket&.instance_variable_get(:@rbuf)
        return false unless left && left.bytesize == socket.instance_variable_get(:@rbuf_offset).to_i

        io = socket.io
        !(io.respond_to?(:pending) && io.pending.positive?) && !io.to_io.wait_readable(0)
      end

      def locked
        @lock.synchronize do
          # After a fork, the parent's connections aren't ours: one person's answer could reach another. They aren't closed
          # either, since that would end them for the parent.
          @kept.clear unless @process == Process.pid
          @process = Process.pid
          yield
        end
      end
    end
  end

  class Service # :nodoc: all
    LIMIT = 10 # seconds for a whole call: the lookup of the name, both tries and the wait between them
    LARGEST = 32 * 1024 * 1024
    # They end by themselves: our service seldom needs a third or a fourth. What is known never goes out in clear.
    MOST_ROUNDS = 5
    ACCEPTED = 1024 * 1024 # as much as the service takes at once, today
    MOST_TO_SEARCH = 20_000_000
    SHORTEST_PIECE = 4 # shorter ones stand everywhere
    # What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
    # and so does a letter with an accent behind it, which can be one character elsewhere.
    BETWEEN = /
      [A-Za-z0-9][\u{300}-\u{36F}]|
      &[#A-Za-z0-9]{1,10};|\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]
    /x
    HEX = "(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])"
    # A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`.
    OTHER_LETTER = /
      \xEF\xBC[\x90-\x99\xA1-\xBA]|\xEF\xBD[\x81-\x9A]|
      &\#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);|
      &\#[Xx]0*#{HEX};|(?:\\u00|\\x|%)#{HEX}
    /nx
    NO_NONCE = "This isn't an answer to this check. If it says so each time, something on the way takes the header " \
               "Check-Nonce away"
    NAME = /\A[A-Z][A-Z0-9_]*_[1-9][0-9]*\z/

    attr_reader :address, :key

    def initialize(address, key)
      @address = address.delete_suffix("/")
      @key = key
      # https, or this computer: a key and a text go over nothing else.
      form = %r{\A(https://([a-z0-9.-]+|\[[0-9a-f:.]+\])|http://(localhost|127\.0\.0\.1|\[::1\]))(:[0-9]{1,5})?\z}i
      return if @address.match?(form)

      Error.raise_bare Error.new("bad_address", "The address has to be https://, a name, and no more")
    end

    def self.now = Process.clock_gettime(Process::CLOCK_MONOTONIC)

    # Sends messages in parts, if they are more than the service takes at once. before: the chat with the first of them, if
    # it was checked: those don't go. A value that a part gives away can stand in one before it: then all of them go once
    # more, with all that is known. Gives whether all of them went, too.
    def check_all(messages, known, finish, before = nil)
      count = before ? before.contents.size : 0
      checked, clean = check_once(messages.drop(count), known, finish, count)
      clean &&= !(before && checked.contents && Service.gives_away?(checked, before, messages))
      rounds = 1
      until clean
        bad_answer(checked.id) if rounds == MOST_ROUNDS
        checked, clean = check_once(messages, checked.known, finish, 0)
        rounds += 1
      end
      checked = checked.with(known:) unless checked.contents # after a refusal the chat still knows what it knew before
      [checked, rounds > 1 || before.nil?]
    end

    # The longest run of plain letters and digits in a value, the first one of equally long ones. It stays whole where
    # the value is written in another way, as with `\/`, `&amp;` or `%2B`, unless a
    # letter itself is (see OTHER_LETTER).
    def self.piece_of(value)
      value.split(BETWEEN).reduce("") { |longest, run| run.size > longest.size ? run : longest }
    end

    # All of them, without what stands between: the same in most spellings.
    def self.letters_of(value) = value.split(BETWEEN).join

    # Whether a value that is new since then stands in one of its texts. Of a secret, a piece is enough: it can be
    # written in another way there, or have a name in it. The app's own words stay as they are.
    def self.gives_away?(now, before, messages)
      secrets = now.known["values"].slice(*now.secrets)
      fresh = now.known["values"].except(*before.known["values"].keys).values
      old = before.contents.zip(messages).reject { |_, m| %w[system developer].include?(m[:role]) }.map(&:first)
      # To look for so much would take longer than to send it.
      return true if fresh.size * old.sum(&:size) > MOST_TO_SEARCH
      return true if old.any? { |text| fresh.any? { |value| text.include?(value) } }

      # Also a known value that turned out to be one: `password: ` and an address.
      news = secrets.except(*before.secrets).values
      pieces = news.map { |value| piece_of(value) }
      return false if pieces.empty? || old.empty?
      return true if pieces.any? { |piece| piece.size < SHORTEST_PIECE }

      return true if news.any? { |value| value.b.match?(OTHER_LETTER) }
      return true if secrets.size * news.sum(&:size) > MOST_TO_SEARCH

      # The other names go back into the text: a piece can begin before one, and end in it. So does a secret that is
      # a part of a new one, there perhaps in another spelling.
      all = news.map { |value| [value, letters_of(value)] }
      parts = secrets.select do |_, value|
        letters = letters_of(value)
        all.any? { |one, its| one != value && (one.include?(value) || (its != letters && its.include?(letters))) }
      end
      whole_of = Restore.with_values(now.known["values"].except(*now.secrets).merge(parts))
      left = MOST_TO_SEARCH / pieces.size
      old.any? do |text|
        whole = whole_of.(text.b, left)
        next true if whole.nil? || whole.match?(OTHER_LETTER)

        left -= whole.bytesize
        pieces.any? { |piece| whole.include?(piece) }
      end
    end

    # One request, tried once more where that can help. skipped: messages before these that the service has seen.
    def check(messages, known, finish, skipped = 0)
      whole = Memory.now
      body = body_of(messages, known)
      answer, text = ask(body, finish)
      read = parsed(text)
      status = answer.code.to_i
      Error.raise_bare Error.of_answer(status, read, answer["x-request-id"], skipped) unless status == 200

      unless answer?(read, messages) && (!read["ok"] || keeps?(read["known"], known))
        bad_answer(read.is_a?(Hash) && read["id"])
      end
      Checked.new(
        id: read["id"],
        contents: read["messages"]&.map { |m| m["content"] },
        found: read["found"].map { |f| f.merge("message" => f["message"] + skipped).freeze }.freeze,
        attack: read["attack"],
        **%i[secrets not_in_answers not_in_tools not_in_links].to_h { |list| [list, read[list.to_s]] },
        known: read["known"],
        whole:
      )
    end

    # Whether it can be what `known` gave: the value behind each name, and a text of ours.
    def self.known?(given)
      return false unless given.is_a?(Hash) && given["values"].is_a?(Hash) && given["state"].is_a?(String)

      given["values"].all? { |name, value| name.is_a?(String) && name.match?(NAME) && value.is_a?(String) && !value.empty? }
    end

    private

    def bad_answer(id)
      id = Error.matching(id, Error::ID)
      Error.raise_bare Error.new("bad_answer", "The answer isn't a finished check", status: 200, id:)
    end

    def body_of(messages, known)
      JSON.generate({ messages: messages.map { |m| m.slice(:role, :content) }, known: }.compact)
    end

    # An empty message at the end of a part. Only the last `user` message of a request can refuse all of it, and where one
    # comes in a later part, an old one shouldn't.
    BEHIND = { role: "user", content: "" }.freeze

    # How many of the messages the service takes at once; at least one, whose size is the service's matter.
    def fitting(messages, known)
      return messages.size if messages.size <= 1000 && body_of(messages, known).bytesize <= ACCEPTED

      size = body_of([BEHIND], known).bytesize
      count = messages.each_with_index.find_index do |m, i|
        size += JSON.generate(m.slice(:role, :content)).bytesize + 1
        size > ACCEPTED || i == 999
      end
      # Else, without the empty one all of them would fit, but for a few bytes.
      [count || (messages.size - 1), 1].max
    end

    # The chat, and whether no part gave away a value of one before it.
    def check_once(messages, known, finish, skipped)
      all = nil
      parts = []
      at = 0
      while at < messages.size
        given = all ? all.known : known
        rest = messages.drop(at)
        some = rest.shift(fitting(rest, given))
        empty = rest.any? { |message| message[:role] == "user" } ? [BEHIND] : []
        checked = check(some + empty, given, finish, skipped + at)
        checked = checked.with(contents: checked.contents.first(some.size)) if checked.contents
        all = all ? all.and(checked, some) : checked
        return all, true unless all.contents

        parts << [checked, some]
        at += some.size
      end
      [all, parts[...-1].none? { |part, some| Service.gives_away?(all, part, some) }]
    end

    def ask(body, finish)
      [false, true].each do |last|
        answer, text = ask_once(body, finish, last)
        if text == :no_nonce
          Error.raise_bare Error.new("bad_answer", NO_NONCE, status: 200)
        elsif answer
          said = answer["retry-after"].to_s
          wait = said.match?(/\A[0-9]+\z/) ? said.to_i : 1
          again = %w[429 503].include?(answer.code)
          return answer, text if last || !again || Service.now + wait >= finish

          sleep(wait)
        elsif Service.now >= finish
          Error.raise_bare Error.new("timeout", "No answer within 10 seconds")
        elsif text == :broken && body.bytesize > ACCEPTED
          # The service says 413 and closes while we still send, so we can't read it.
          Error.raise_bare Error.new("body_too_large", Error::TOO_MUCH)
        end
      end
      Error.raise_bare Error.new("no_connection", "The service can't be reached")
    end

    # No answer: there was no connection, or the time was up; with :broken, a new connection was there and broke. (A used
    # one can have been dead before.)
    def ask_once(body, finish, last)
      connection = nil
      is_new = false
      # The others may be dead too, so the second try takes a new one.
      Idle.take_all(address).each(&:finish) if last
      # A limit for each read isn't enough: an answer that comes letter by letter would never end.
      answer, text = Timeout.timeout([finish - Service.now, 0.001].max) do
        connection = Idle.take(address)
        is_new = connection.nil?
        connection ||= connect
        read(connection, body)
      end
      # Only one that gave a whole answer is used again, whatever ended the others: an error, or a kill of the thread.
      if text.is_a?(String) && connection.started?
        Idle.keep(address, connection)
        connection = nil
      end
      [answer, text]
    rescue StandardError
      [nil, (:broken if connection && is_new)] # and not the error: some quote the answer
    ensure
      connection.finish if connection&.started?
    end

    def connect
      uri = URI(address)
      # Net::HTTP by itself takes the proxy for http alone. This computer needs none.
      proxy = uri.scheme == "https" ? uri.find_proxy : nil
      http = Net::HTTP.new(uri.hostname, uri.port, proxy&.hostname, proxy&.port, proxy&.user, proxy&.password)
      http.use_ssl = uri.scheme == "https"
      http.max_retries = 0
      http.ignore_eof = false # an answer that is cut off is an error
      http.keep_alive_timeout = 60
      http.open_timeout = http.read_timeout = http.write_timeout = http.ssl_timeout = LIMIT
      http.start
    end

    # A redirect isn't followed. The text is nil if it is too long, or if it answers another question: then it could hold
    # another person's values.
    def read(connection, body)
      nonce = SecureRandom.urlsafe_base64(16)
      headers = {
        "Check-Nonce" => nonce,
        "Authorization" => "Bearer #{key}",
        "Content-Type" => "application/json",
        "User-Agent" => "archangelmichael-ruby/#{VERSION}",
        "Accept-Encoding" => "identity"
      }
      text = "".b
      answer = connection.request(Net::HTTP::Post.new("/v1/check", headers).tap { |post| post.body = body }) do |response|
        given = response.get_fields("check-nonce")
        return response, :no_nonce if response.code == "200" && given != [nonce]

        response.read_body do |piece|
          text << piece
          return response, nil if text.bytesize > LARGEST
        end
      end
      [answer, text]
    end

    # nil if it can't be read, and not the parser's error, which quotes the text.
    def parsed(text)
      text = text.to_s.dup.force_encoding(Encoding::UTF_8)
      JSON.parse(text, freeze: true, allow_duplicate_key: true) if text.valid_encoding?
    rescue JSON::ParserError
      nil
    end

    # Whether it is what the contract says, for these messages.
    def answer?(read, sent)
      texts = ->(list) { list.is_a?(Array) && list.all?(String) }
      place = ->(n) { n.is_a?(Integer) && !n.negative? }
      found = lambda do |f|
        f.is_a?(Hash) && f.values_at("message", "start", "end").all?(&place) && f["message"] < sent.size &&
          texts.(f["names"]) && f.key?("text") && (f["text"].nil? || f["text"].is_a?(String))
      end
      return false unless read.is_a?(Hash) && read.key?("messages")

      right = case read["ok"]
              when true then for_sent?(read["messages"], sent)
              when false then read["messages"].nil?
              end
      right && read["id"].is_a?(String) && [true, false].include?(read["attack"]) &&
        read["found"].is_a?(Array) && read["found"].all?(&found) &&
        read.values_at("secrets", "not_in_answers", "not_in_tools", "not_in_links").all?(&texts) &&
        Service.known?(read["known"]) && (!read["ok"] || true?(read, sent))
    end

    # Whether what was found, put into the texts that were sent, gives the texts that came back. Without this, a value that
    # `found` calls masked could still stand there, or another person's text.
    def true?(read, sent)
      found = read["found"].select { |f| f["text"] }.group_by { |f| f["message"] }
      values = read["known"]["values"]
      sent.each_with_index.all? do |message, i|
        text = message[:content].b
        came = read["messages"][i]["content"].b
        made = "".b
        at = 0
        found.fetch(i, []).each do |f|
          put, from, to = f.values_at("text", "start", "end")
          return false if from < at || to < from || to > text.bytesize

          made << text[at...from] << put.b
          at = to
          # The value has to have stood there, perhaps as names of ours, or with escapes, which the service has read.
          value = values[put]
          there = text[from...to]
          return false if value && !there.match?(/[\\%&]/n) &&
                          [there, Restore.names(there, values)].none? { |bytes| bytes.include?(value.b) }

          # A name that nobody gave; and with a digit behind it, SECRET_1 is another one.
          return false if value ? came[made.bytesize]&.match?(/[0-9]/) : put.match?(NAME)
        end
        made + text[at..] == came
      end
    end

    def for_sent?(messages, sent)
      messages.is_a?(Array) && messages.size == sent.size && messages.zip(sent).all? do |m, s|
        m.is_a?(Hash) && m["role"] == s[:role] && m["content"].is_a?(String)
      end
    end

    # A name keeps its value as long as the chat lasts.
    def keeps?(now, before)
      before.nil? || before["values"].all? { |name, value| now["values"][name] == value }
    end
  end
  private_constant :Idle, :Service
end
