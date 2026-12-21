class Sdg < Formula
  desc "Constraint-aware synthetic data generator CLI for enterprise relational databases"
  homepage "https://github.com/cosmicbluedot/sdg-studio"
  version "0.2.2"
  license "Apache-2.0"

  url "https://github.com/cosmicbluedot/sdg-studio/releases/download/v#{version}/sdg-cli.jar"
  sha256 "b68efe42265a3eb02c22164efa5aa8646ae163f468135205c50990334e6ee6fe"

  depends_on "openjdk@25"

  def install
    libexec.install "sdg-cli.jar"
    bin.write_jar_script libexec/"sdg-cli.jar", "sdg", java_version: "25"
  end

  test do
    assert_match "sdg", shell_output("#{bin}/sdg --version")
  end
end
