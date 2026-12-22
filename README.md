# BetterGhasts

A Paper plugin (26.2) that speeds up ridden Happy Ghasts, with an extra boost above the clouds.

## Features

- Speeds up ridden Happy Ghasts (default `2.0x`, range `0.25` to `25.0`).
- Extra speed boost when flying above the clouds (default `4.0x` at `Y >= 196.0`).
- Only the normal boost applies in the Nether and the End (cloud boost is disabled there).
- Configure speed and cloud height in-game with `/betterghasts` or in `config.yml`.
- Safe to uninstall at any time; Happy Ghasts automatically return to vanilla speed.

## Commands

- `/betterghasts` - Show all current settings.
- `/betterghasts <speed|cloud-speed|cloud-height>` - Show a single setting.
- `/betterghasts <speed|cloud-speed|cloud-height> <value>` - Update a setting immediately and save `config.yml`.
- `/betterghasts reset` - Reset all settings to defaults.
- `/betterghasts reload` - Reload `config.yml` asynchronously.

## Permissions

- `betterghasts.admin` (default: `op`) - View, edit, reset, and reload the BetterGhasts configuration.

## Building

Requires Java 25+.

```bash
mvn clean package
```

Output JAR: `target/betterghasts-2.1.0-26.2.jar`

## Installation

1. Download the [latest JAR](https://github.com/onecloudboy/BetterGhasts/releases/latest/download/betterghasts-2.0.2-26.2.jar).
2. Copy the JAR into your server's `plugins/` directory.
3. Start or restart the server.
4. Edit `plugins/BetterGhasts/config.yml` (and run `/betterghasts reload`), or configure settings directly in-game with `/betterghasts`.

## License

Licensed under the GNU General Public License v3.0. See [LICENSE](LICENSE).

## AI Disclosure

Generative AI tools were used during the development of this project to assist with code generation, debugging, and documentation. All AI-generated outputs were reviewed, tested, and modified by the maintainer(s) to ensure accuracy, security, and quality.
