{
  description =
    "homevideo-process -- turns ripped home video discs into videos in Immich.";

  inputs = {
    nixpkgs.url = "nixpkgs/nixos-26.05";
    utils.url = "github:numtide/flake-utils";
    nix-helpers = {
      url = "github:fudoniten/fudo-nix-helpers";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs = { self, nixpkgs, utils, nix-helpers, ... }:
    utils.lib.eachDefaultSystem (system:
      let
        pkgs = nixpkgs.legacyPackages."${system}";
        helpers = nix-helpers.legacyPackages."${system}";
        cljLibs = { };

        # ffmpeg/ffprobe for the encode. The headless build has libx264,
        # AAC and bwdif, and none of the X11/audio-device baggage.
        ffmpeg = pkgs.ffmpeg-headless;
      in {
        packages = rec {
          default = homevideoProcess;

          homevideoProcess = helpers.mkClojureBin {
            name = "org.fudo/homevideo-process";
            primaryNamespace = "homevideo.cli";
            src = ./.;
          };

          deployContainer = helpers.deployContainers {
            name = "homevideo-process";
            repo = "registry.burg.fudo.link";
            # `latest` is what the cluster runs (imagePullPolicy: Always);
            # the commit tag is there to roll back to.
            tags = [ "latest" ] ++ pkgs.lib.optional (self ? shortRev) self.shortRev;
            # The cluster's registry accepts unauthenticated pushes from the
            # LAN; without this deployContainers stops to ask for a login.
            requireAuth = false;
            environmentPackages = [ ffmpeg ];
            pathEnv = [ ffmpeg ];
            entrypoint = [ "${homevideoProcess}/bin/homevideo-process" ];
            verbose = true;
          };
        };

        checks = {
          clojureTests = helpers.mkClojureTests {
            name = "org.fudo/homevideo-process";
            src = ./.;
          };
        };

        devShells = rec {
          default = updateDeps;
          updateDeps = pkgs.mkShell {
            buildInputs = [ (helpers.updateClojureDeps cljLibs) ];
          };
          dev = pkgs.mkShell {
            buildInputs = [ pkgs.clojure ffmpeg ];
          };
        };

        apps = rec {
          default = deployContainer;
          deployContainer = {
            type = "app";
            program = "${self.packages."${system}".deployContainer}/bin/deployContainers";
          };
        };
      });
}
