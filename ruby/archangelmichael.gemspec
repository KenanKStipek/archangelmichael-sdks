# frozen_string_literal: true

require_relative "lib/archangelmichael/version"

Gem::Specification.new do |spec|
  spec.name = "archangelmichael"
  spec.version = ArchangelMichael::VERSION
  spec.summary = "Check a text before you send it to an AI, and put the real values back into its answer."
  spec.author = "Kenan Stipek"
  spec.homepage = "https://archangelmichael.app"
  spec.license = "Apache-2.0"
  spec.required_ruby_version = ">= 3.3"
  spec.files = Dir.chdir(__dir__) { Dir["lib/**/*.rb"] + %w[README.md LICENSE NOTICE] }
  # Not on RubyGems: `gem push` refuses every other host than this one, which doesn't exist.
  spec.metadata["source_code_uri"] = "https://github.com/KenanKStipek/archangelmichael-sdks"
  spec.metadata["allowed_push_host"] = "https://not-published.invalid"
end
