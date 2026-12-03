{
  description = "scalals";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.11";
    nix-filter.url = "github:numtide/nix-filter";
    flake-compat = {
      url = "github:edolstra/flake-compat";
      flake = false;
    };
    flake-utils.url = "github:numtide/flake-utils";
    git-hooks = {
      inputs = {
        nixpkgs.follows = "nixpkgs";
      };
      url = "github:cachix/git-hooks.nix";
    };
    sbt = {
      inputs = {
        nixpkgs.follows = "nixpkgs";
        flake-utils.follows = "flake-utils";
      };
      url = "github:zaninime/sbt-derivation";
    };
    treefmt-nix = {
      inputs.nixpkgs.follows = "nixpkgs";
      url = "github:numtide/treefmt-nix";
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      nix-filter,
      flake-utils,
      git-hooks,
      sbt,
      treefmt-nix,
      ...
    }:
    flake-utils.lib.eachSystem
      [
        "aarch64-linux"
        "aarch64-darwin"
        "x86_64-darwin"
        "x86_64-linux"
      ]
      (
        system:
        let
          filter = nix-filter.lib;

          jreHeadlessOverlay = _: prev: { jre = prev.openjdk21_headless; };

          scalafmtOverlay = final: prev: {
            scalafmt = prev.scalafmt.overrideAttrs (
              old:
              let
                version = builtins.head (
                  builtins.match ''[ \n]*version *= *"([^ \n]+)".*'' (builtins.readFile ./.scalafmt.conf)
                );
                outputHash = "sha256-NTi63ufQE9FX6AR3TJMzE9rYm1FuKZVuXTTSaf3IxVc=";
              in
              {
                inherit version;
                passthru = {
                  inherit outputHash;
                };
                buildInputs = [
                  (prev.stdenv.mkDerivation {
                    name = "scalafmt-deps-${version}";
                    buildCommand = ''
                      export COURSIER_CACHE=$(pwd)
                      ${prev.coursier}/bin/cs fetch org.scalameta:scalafmt-cli_2.13:${version} > deps
                      mkdir -p $out/share/java
                      cp $(< deps) $out/share/java/
                    '';
                    outputHashMode = "recursive";
                    inherit outputHash;
                    outputHashAlgo = if outputHash == "" then "sha256" else null;
                  })
                ];
              }
            );
          };

          pkgs = import nixpkgs {
            inherit system;
            overlays = [
              jreHeadlessOverlay
              scalafmtOverlay
            ];
          };

          inherit (pkgs) lib stdenvNoCC;

          treefmtEval = treefmt-nix.lib.evalModule pkgs ./treefmt.nix;

          zig = pkgs.zig_0_17;

          mkShell = pkgs.mkShell.override { stdenv = stdenvNoCC; };

          clang = pkgs.writeScriptBin "clang" ''
            #!${pkgs.bash}/bin/bash

            declare -a args
            for arg; do
              arg="''${arg/-unknown-/-}"
              arg="''${arg/-apple-darwin-none/-macos-none}"
              args+=( "$arg" )
            done
            exec ${zig}/bin/zig cc "''${args[@]}"
          '';

          clangpp = pkgs.writeShellApplication {
            name = "clang++";
            runtimeInputs = [ pkgs.gnused ];
            text = ''
              declare -a args=()
              declare -a tmpfiles=()
              trap '[[ "''${#tmpfiles[@]}" -gt 0 ]] && rm -v "''${tmpfiles[@]}"' EXIT
              for arg; do
                 case "$arg" in
                   @* )
                     infile="''${arg:1}"
                     resp=$( mktemp )
                     tmpfiles+=( "$resp" )
                     sed -e 's,-unknown-,-,' -e 's,-apple-darwin-none,-macos-none,' "$infile" >> "$resp"
                     args+=( "@$resp" )
                     ;;
                   * )
                     arg="''${arg/-unknown-/-}"
                     arg="''${arg/-apple-darwin-none/-macos-none}"
                     args+=( "$arg" )
                 esac
              done
              ${zig}/bin/zig c++ "''${args[@]}"
            '';
          };

          buildInputs = lib.optional (system == "x86_64-darwin") pkgs.apple-sdk_14;

          nativeBuildInputs = with pkgs; [
            git
            ninja
            zig
            which
            clang
            clangpp
          ];
        in
        {
          formatter = treefmtEval.config.build.wrapper;

          packages = rec {
            inherit (pkgs) scalafmt;

            scalals = sbt.lib.mkSbtDerivation rec {
              inherit pkgs buildInputs nativeBuildInputs;

              overrides = {
                stdenv = stdenvNoCC;
              };

              pname = "scalals-native";

              # read the first non-empty string from the VERSION file
              version = builtins.head (builtins.match "[ \n]*([^ \n]+).*" (builtins.readFile ./VERSION));

              depsSha256 = "sha256-axMW78xcVrHCiAYLS2eXZqiH/ATJX9xi9Dq8k6FoZUY=";

              src = filter {
                root = self;
                include = [
                  "native"
                  "project"
                  "shared"
                  ./.jvmopts
                  ./build.sbt
                ];
              };

              # explicitly override version from sbt-dynver which does not work within a nix build
              patchPhase = ''
                echo 'ThisBuild / version := "${version}"' > version.sbt
              '';

              env = {
                SCALANATIVE_MODE = "release-fast"; # {debug, release-fast, release-full}
                SCALANATIVE_LTO = if stdenvNoCC.hostPlatform.isLinux then "full" else "none"; # {none, full, thin}
                XDG_CACHE_HOME = "xdg_cache"; # needed by zig cc for a writable directory

                NIX_CFLAGS_COMPILE =
                  lib.optionalString (stdenvNoCC.hostPlatform.isLinux && stdenvNoCC.hostPlatform.isx86_64)
                    # zig uses -march=native by default
                    "-march=sandybridge";
              };

              buildPhase =
                lib.optionalString stdenvNoCC.hostPlatform.isDarwin ''
                  export SBT_GLOBAL_SERVER_DIR="$TMPDIR/sbt_sock.d"
                ''
                + ''
                  sbt --client 'tpolecatReleaseMode ; project scalalsNative ; show nativeConfig ; ninjaCompile ; ninja'
                  mapfile -n 1 -t targetDir < <(sbt --no-server 'print target')
                  ninja -f "$targetDir/build.ninja"
                '';

              dontPatchELF = true;

              depsWarmupCommand = "sbt --server 'tpolecatDevMode ; scalalsNative/compile'";

              overrideDepsAttrs = _final: _base: {
                preInstall = ''
                  rm -rf $SBT_DEPS/project/.sbtboot/cache/
                '';
              };

              installPhase = ''
                mkdir --parents $out/bin
                cp "$(ninja -f "$targetDir/build.ninja" -t targets rule exe)" $out/bin/scalals
              '';
            };
            default = scalals;
          };

          apps.default = flake-utils.lib.mkApp {
            drv = self.packages.${system}.default;
            exePath = "/bin/scalals";
          };

          checks = {
            pre-commit-check = git-hooks.lib.${system}.run {
              src = ./.;
              hooks = {
                actionlint = {
                  enable = true;
                  # override version of actionlint which accepts macos-15-intel runners
                  package = pkgs.actionlint.overrideAttrs {
                    version = "1.7.8";
                    src = pkgs.fetchFromGitHub {
                      owner = "rhysd";
                      repo = "actionlint";
                      tag = "v1.7.8";
                      hash = "sha256-0bUWsEBfIZdl+wPt4nysZ5SbSz8AaRg1WutqMxCqdfk=";
                    };
                    vendorHash = "sha256-JWdVcX1wAituPb0N4Sg6tM9gsygEPFUblBPH2YcpBvE=";
                  };
                };
                nix-fmt = {
                  enable = true;
                  name = "nix fmt";
                  entry = "${pkgs.nixfmt}/bin/nixfmt";
                  types = [ "nix" ];
                };
                scalafmt = {
                  enable = true;
                  name = "scalafmt";
                  entry = "${pkgs.scalafmt}/bin/scalafmt --respect-project-filters";
                  types = [ "scala" ];
                };
              };
            };
          };

          devShells = {
            default = mkShell {
              name = "scalals";

              env.SBT_TPOLECAT_DEV = "1";

              inherit (self.checks.${system}.pre-commit-check) shellHook;
              inherit buildInputs;

              packages = [ pkgs.metals ];
              nativeBuildInputs = nativeBuildInputs ++ [ pkgs.sbt ];
            };

            graalVM = pkgs.mkShell {
              name = "scalals / graalvm";

              inherit (self.checks.${system}.pre-commit-check) shellHook;
              inherit buildInputs;

              nativeBuildInputs = [
                pkgs.graalvmPackages.graalvm-ce
                pkgs.sbt
              ];
            };
          }
          // (lib.optionalAttrs (system == "x86_64-linux") (
            let
              inherit (pkgs.pkgsCross.aarch64-multiplatform-musl) llvmPackages_18 mkShell;
              llvm-bin = llvmPackages_18.libcxxStdenv.mkDerivation {
                name = "clang-llvm-bin";
                dontUnpack = true;
                dontConfigure = true;
                dontBuild = true;
                installPhase = ''
                  mkdir $out
                  ln -sT $NIX_CC/bin/$CC $out/clang
                  ln -sT $NIX_CC/bin/$CXX $out/clang++
                '';
              };
            in
            {
              aarch64-cross = mkShell.override { stdenv = llvmPackages_18.libcxxStdenv; } {
                name = "scalals-arm64";

                # scala-native uses $LLVM_BIN to resolve clang and clang++
                env.LLVM_BIN = llvm-bin;
                env.NIX_CFLAGS_LINK = "-static";

                nativeBuildInputs = [
                  pkgs.lld_18
                  pkgs.git
                  pkgs.ninja
                  pkgs.which
                  pkgs.sbt
                ];
              };
            }
          ));

          # compatibility for nix < 2.7.0
          defaultApp = self.apps.${system}.default;
          defaultPackage = self.packages.${system}.default;
          devShell = self.devShells.${system}.default;
        }
      );
}
