# frozen_string_literal: true

module ArchangelMichael
  # The one error. Never a text, a value or the key in it.
  class Error < StandardError
    # What went wrong, for your program: "refused", "timeout", "rate_limited" ...
    attr_reader :code
    # The HTTP status of the answer; 0 if there was none.
    attr_reader :status
    # The id of the check, to name when you write to us; empty if there is none.
    attr_reader :id
    # What it is about, as "messages[3].content", numbered as in the list that you gave to this check; or empty.
    attr_reader :field

    def initialize(code, sentence, status: 0, id: "", field: "")
      about = [code, ("HTTP #{status}" unless status.zero?), (id unless id.empty?)].compact
      super("#{sentence} (#{about.join(", ")})")
      @code = code
      @status = status
      @id = id
      @field = field
    end

    TOO_MUCH = "Cut the long text into several messages and check them in one list: this is too much at once"
    SAYS = {
      "unauthorized" => "The service doesn't know this key",
      "plan_required" => "The account has no plan and no trial",
      "hosted_paused" => "The account's trial is used up, or its plan has ended",
      "scope_missing" => "This key may not check texts: make one in the console that may",
      "known_too_large" => "More names than one chat may have: leave that message out of the chat",
      "body_too_large" => TOO_MUCH,
      "too_many_messages" => TOO_MUCH,
      "text_too_long" => "Take a live key: one for testing checks short texts only",
      "sdk_outdated" => "This version of the SDK has a mistake: install the newest",
      "rate_limited" => "Too many checks: wait, and try again",
      "http_error" => "This wasn't an answer of the service's"
    }.freeze
    ID = /\A[A-Za-z0-9_-]{1,64}\z/
    private_constant :SAYS

    # Raised here, where no variable holds a text: some crash reports take the variables of the place that raises.
    def self.raise_bare(error) # :nodoc:
      raise error
    end

    # What the service said instead of a finished check. Its own words aren't passed on, since they could repeat the text:
    # only what has the form of a code, a place, a number or an id. skipped: how many messages before these the service has
    # seen; the program's list has them too.
    def self.of_answer(status, body, id_of_header, skipped) # :nodoc:
      said = body.is_a?(Hash) ? body : {}
      code = matching(said["code"], /\A[a-z][a-z0-9_]{0,39}\z/)
      code = "http_error" if code.empty?
      field = matching(said["field"], /\A(messages|known)(\[[0-9]{1,6}\])?(\.[A-Za-z0-9_-]{1,40})?\z/)
      field = field.sub(/[0-9]+(?=\])/) { |n| (n.to_i + skipped).to_s }
      limit = "at most #{said["limit"]}" if said["limit"].is_a?(Integer)
      sentence = [SAYS.fetch(code, "The text was not checked"), (field unless field.empty?), limit].compact.join(", ")
      id = [said["id"], id_of_header, ""].find { |x| x == "" || !matching(x, ID).empty? }
      new(code, sentence, status:, id:, field:)
    end

    def self.matching(value, form) # :nodoc:
      value.is_a?(String) && value.match?(form) ? value : ""
    end
  end
end
