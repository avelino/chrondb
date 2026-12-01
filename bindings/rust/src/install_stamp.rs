// What identifies an installed native library.
//
// Shared verbatim by `build.rs` and `src/setup.rs` through `include!`, because
// both decide whether the cached library is current and a format that drifted
// between them would make one of them always wrong. Nothing here may depend on
// the crate: `build.rs` compiles separately.

/// Name of the file recording which library was installed into a cache
/// directory.
pub const INSTALL_STAMP: &str = ".chrondb-lib-version";

/// What the stamp of a given build looks like.
///
/// The platform belongs in it as much as the version does: the same version
/// built for another platform is a different artifact, and a cache directory
/// carried between machines would otherwise pass as current.
pub fn install_stamp_contents(version: &str, platform: &str) -> String {
    format!("{version} {platform}\n")
}

/// Records which library was just installed, next to the library itself.
pub fn write_install_stamp(
    lib_dir: &std::path::Path,
    version: &str,
    platform: &str,
) -> std::io::Result<()> {
    std::fs::write(
        lib_dir.join(INSTALL_STAMP),
        install_stamp_contents(version, platform),
    )
}

/// Whether the library already in `lib_dir` is the one this build wants.
///
/// The library carries no version of its own: nothing in it can be asked what
/// it is, so the only identity available is the one written down at install
/// time. An install with no stamp predates this check and counts as stale,
/// which costs one download and ends the class of bug where raising the
/// dependency silently keeps loading the previous library.
pub fn stamp_matches(
    lib_dir: &std::path::Path,
    lib_name: &str,
    version: &str,
    platform: &str,
) -> bool {
    if !lib_dir.join(lib_name).exists() {
        return false;
    }
    // A `-dev` build resolves to the rolling `latest` release, which moves
    // under a label that never changes. No stamp can prove such a copy is
    // current, so none is believed.
    if version.contains("-dev") {
        return false;
    }
    std::fs::read_to_string(lib_dir.join(INSTALL_STAMP))
        .map(|found| found.trim() == install_stamp_contents(version, platform).trim())
        .unwrap_or(false)
}
