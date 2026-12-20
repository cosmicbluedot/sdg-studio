class Sdg < Formula
  desc "Constraint-aware synthetic data generator CLI for enterprise relational databases"
  homepage "https://github.com/cosmicbluedot/sdg-studio"
  version "1.1.0"
  license "Apache-2.0"

  url "https://github.com/cosmicbluedot/sdg-studio/releases/download/v#{version}/sdg-cli.jar"
  sha256 "18c29a8a123f6769d813ffd45d84405ff2c7158fbfacac4296569b996ab3cbe1"

  depends_on "openjdk@25"

  def install
    libexec.install "sdg-cli.jar"
    bin.write_jar_script libexec/"sdg-cli.jar", "sdg", java_version: "25"
  end

  test do
    assert_match "sdg", shell_output("#{bin}/sdg --version")
  end
end
