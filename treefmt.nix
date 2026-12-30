{ ... }:
{
  # Used to find the project root
  projectRootFile = "build.sbt";
  programs = {
    actionlint.enable = true;
    nixfmt.enable = true;
    scalafmt.enable = true;
    shfmt = {
      enable = true;
      includes = [
        "*.sh"
        "*.bash"
        "*.envrc"
        "*.envrc.*"
        ".github/crosscompile"
        ".github/update-hash"
      ];
    };
    yamlfmt.enable = true;
  };
}
