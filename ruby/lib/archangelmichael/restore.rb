# frozen_string_literal: true

require "json"

module ArchangelMichael
  # Puts the values back into one text, whole or part by part. It works on bytes: a text can be cut within a letter.
  #
  # It knows whether it is inside of a web address: from http: or https:, or from // without a : before it, to the next
  # space, and over spaces too if it stands in angle brackets or quotes. An attacker's page can tell the AI to end with a
  # picture whose address holds a name. With the value in it, the browser would carry it away without a click.
  class Restore # :nodoc: all
    # A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the word's;
    # what a web address begins or ends with; and all that leads into a query or out of it.
    FINDS = %r{\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+|
             [:/>"'?&=;$\[\]\\\x00-\x20]|[^:/>"'?&=;$\[\]\\\x00-\x20A-Za-z0-9_\-.~\#%@+]+}nx
    NO_WORD = /[^A-Za-z0-9_]/n
    STRING = /"(?>[^"\\]+|\\.)*"/n
    # Some versions of Ruby's reader take a comment, or \q for q. A quote in a comment would move all strings.
    STRICT = %r{\A(?>[^"/\\]+|"(?>[^"\\]+|\\["\\/bfnrtu])*")*\z}n
    # An answer that is nothing but one fence of code, as most AIs write JSON.
    FENCE = /\A([ \t\r\n]*```(?:json)?\r?\n)(.*)(```[ \t\r\n]*)\z/imn
    HALVES = /\\(?:ud[89ab][0-9a-f]{2}\\ud[c-f][0-9a-f]{2}|(ud[89a-f][0-9a-f]{2})|.)/in

    # No name is as long as this, with an escape before it and three underscores on each side.
    LONGEST = 300
    DEEPEST = 1000

    # value_of: gives the value for a name (and whether it stands in a web address, and in the query of one), or nil:
    # leave the name.
    def initialize(value_of)
      @value_of = value_of
      @plain = false # in an address that a space ends
      @awaited = [] # the signs that end the others: each address with a sign waits for its own
      @place = 0 # see place_behind
      @before = "".b # the last three characters of the part before
    end

    # The part with the values back in it, in one pass: what was put in isn't looked at again.
    def put(part)
      all = @before + part
      start = @before.bytesize
      back = part.gsub(FINDS) do |find|
        at = start + Regexp.last_match.begin(0)
        case find
        when "\n", "\r"
          @plain = false
          @place = 0
          @awaited.clear
        when "\x00".."\x20"
          @plain = false
          @place = 0
        when ":"
          http = all[[at - 5, 0].max...at].downcase(:ascii)[/https?\z/]
          begins(all, at - http.size) if http
        when "/"
          begins(all, at - 1) if at.positive? && all[at - 1] == "/" && (at < 2 || all[at - 2] != ":")
        when ">", '"', "'"
          @awaited.delete(sign_at(all, at))
          @place = 0
        when /\A[^A-Za-z0-9_%]/n
          # Not with all that came before: a copy of it for each sign takes very long.
          @place = place_behind(find, @place) unless find == ";" && at >= 4 && all[at - 4, 4] == "&amp"
        else next value_in(find)
        end
        find
      end
      pass(part)
      back
    end

    def value_in(find)
      name = find.sub(/\A_{1,3}/, "").sub(/_{1,3}\z/, "") # Markdown's _EMAIL_1_
      value = @value_of.call(name, @plain || @awaited.any?, query?)
      value ? find.sub(name) { value.b } : find
    end

    # Where it goes on behind a sign, or behind a row of those that mean nothing in a query.
    #
    # 0: in no address. 1: in one, before its `?`. 2: in its query, before the `=` of a field. 6: in that field's
    # value. 3 and 4: before the `?` and behind it, but a sign came that can stand in an address and behind one,
    # such as a comma. 5: the name of a field has begun that leads back into the query with its `=`. Brackets and
    # `$` belong to a field's name (`filter[email]=`, `$filter=`), never to its value.
    def place_behind(sign, place)
      return 0 if place.zero? || sign.match?(/["'<>`\\]/n)

      case sign
      when "?" then { 1 => 2, 3 => 5, 4 => 5 }.fetch(place, place)
      when "&" then { 4 => 5, 6 => 2 }.fetch(place, place)
      when "=" then { 2 => 6, 5 => 6 }.fetch(place, place)
      else
        in_name = (place == 5 && ["[", "]", "$"].include?(sign)) || (place == 2 && ["[", "$"].include?(sign))
        in_name ? 5 : { 1 => 3, 3 => 3 }.fetch(place, 4)
      end
    end

    # Whether a + is read as a space here.
    def query? = [2, 6].include?(@place)

    # A sign, with the backslash before it: \" ends only what began behind \", as in HTML that stands in JSON.
    def sign_at(text, at) = at.positive? && text[at - 1] == "\\" ? text[at - 1, 2] : text[at]

    # For an address that begins here.
    def begins(all, at)
      @place = 1 unless query?
      if at.positive? && ["<", '"', "'"].include?(all[at - 1])
        @awaited |= [sign_at(all, at - 1).tr("<", ">")]
      elsif @awaited.empty? # one without a sign doesn't count within one that waits for its own
        @plain = true
      end
    end

    # For a part in which there is nothing to put back.
    def pass(part)
      @before = (@before + part)[-3..] || @before + part
      part
    end

    class << self
      # The value for a name. In the query of a web address an email address has %2B: a server reads a + as a space.
      def for_query(name, value, in_query)
        in_query && name.start_with?("EMAIL_") ? value&.gsub("+", "%2B") : value
      end

      # The bytes with the values for names of ours that stand in them.
      def names(bytes, values) = new(->(name, _, _) { values[name] }).put(bytes)

      # Only to look into: gives bytes with these values in them, whatever stands around their names; nil if they would
      # be more than most.
      def with_values(values)
        # By their kinds, such as EMAIL, of which there are few: a look for each word takes much longer.
        kinds = values.keys.map { |name| name.rpartition("_").first }.uniq
        names = /(?:#{kinds.join("|")})_[1-9][0-9]*/n
        lambda do |bytes, most|
          left = most - bytes.bytesize
          whole = bytes.gsub(names) do |name|
            value = values[name]
            left -= value.bytesize if value
            value && !left.negative? ? value.b : name
          end
          whole unless left.negative?
        end
      end

      # The text with the values back in it. Into JSON they are written as JSON, or a value with a quote in it would become
      # fields that the program believes.
      def text(text, value_of)
        text = bytes(text)
        before, inner, after = text.match(FENCE)&.captures || ["", text, ""]
        back = json(inner, value_of) if inner.match?(/\A[ \t\r\n]*[{\[]/n)
        (back ? before.b << back.b << after : new(value_of).put(text)).force_encoding(Encoding::UTF_8)
      end

      # The same for a text in pieces. A word at the end of a piece waits: it may go on in the next.
      def pieces(pieces, value_of)
        to = new(value_of)
        held = "".b
        pieces.each do |piece|
          held << bytes(piece)
          word = (held.rindex(NO_WORD) || -1) + 1
          word -= 1 if word.positive? && ["\\", "%"].include?(held[word - 1]) # or it is an escape
          # A longer word is no name, so its beginning passes as it is.
          cut = [word, held.bytesize - LONGEST].max
          certain = to.put(held[0...word]) << to.pass(held[word...cut])
          held = held[cut..]
          yield certain.force_encoding(Encoding::UTF_8) unless certain.empty?
        end
        yield to.put(held).force_encoding(Encoding::UTF_8) unless held.empty?
      end

      # The same inside each string of a JSON text. Everything else stays as it is written. nil: it isn't JSON.
      def json(json, value_of)
        json = bytes(json)
        return json if json.strip.empty?
        return unless json.match?(STRICT) && read(json)

        json.gsub(STRING) do |written|
          string = read(written).first.b
          back = new(value_of).put(string)
          back == string ? written : JSON.generate(back.force_encoding(Encoding::UTF_8).scrub("\uFFFD")).b
        end.force_encoding(Encoding::UTF_8)
      end

      # A text as UTF-8, whatever its encoding. Bytes without one, as Net::HTTP gives them, are taken for UTF-8.
      def bytes(text)
        return text.b if [Encoding::UTF_8, Encoding::BINARY, Encoding::US_ASCII].include?(text.encoding)

        text.encode(Encoding::UTF_8, invalid: :replace, undef: :replace).b
      end

      # In a list, so that null is something. Half a character, which Ruby refuses, becomes U+FFFD.
      def read(json)
        whole = json.gsub(HALVES) { |escape| $1 ? "\\ufffd" : escape }.force_encoding(Encoding::UTF_8).scrub("\uFFFD")
        [JSON.parse(whole, max_nesting: DEEPEST, allow_duplicate_key: true)]
      rescue JSON::ParserError
        nil # and not the parser's error, which quotes the text
      end
    end
  end
  private_constant :Restore
end
