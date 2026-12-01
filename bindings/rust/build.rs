//! Build script for ChronDB Rust bindings.
//!
//! This script optionally pre-downloads the native library during compilation.
//! The library will also be downloaded at runtime if not found, so this step
//! is not strictly necessary but can speed up the first run.

use std::env;
use std::fs;
use std::path::{Path, PathBuf};

/// Standard location for ChronDB shared library: ~/.chrondb/lib/
fn chrondb_home_lib_dir() -> Option<PathBuf> {
    dirs::home_dir().map(|h| h.join(".chrondb").join("lib"))
}

fn get_lib_name(target_os: &str) -> &'static str {
    match target_os {
        "macos" => "libchrondb.dylib",
        "linux" => "libchrondb.so",
        "windows" => "chrondb.dll",
        _ => "libchrondb.so",
    }
}

// The stamp format is shared with `src/setup.rs`. A format that drifted between
// the two would make one of them always wrong about what is installed.
include!("src/install_stamp.rs");

/// The release artifact's platform label for the target being built, or `None`
/// when no library is published for it.
fn platform_for_target() -> Option<&'static str> {
    let target_os = env::var("CARGO_CFG_TARGET_OS").ok()?;
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").ok()?;
    match (target_os.as_str(), target_arch.as_str()) {
        ("linux", "x86_64") => Some("linux-x86_64"),
        ("linux", "aarch64") => Some("linux-aarch64"),
        ("macos", "x86_64") => Some("macos-x86_64"),
        ("macos", "aarch64") => Some("macos-aarch64"),
        _ => None,
    }
}

fn download_library(lib_dir: &PathBuf) -> Result<(), Box<dyn std::error::Error>> {
    let target_os = env::var("CARGO_CFG_TARGET_OS")?;
    let pkg_version = env::var("CARGO_PKG_VERSION")?;
    let lib_name = get_lib_name(&target_os);

    let platform = match platform_for_target() {
        Some(p) => p,
        None => {
            eprintln!(
                "cargo:warning=No pre-built library for this target. Will download at runtime."
            );
            return Ok(());
        }
    };

    let (release_tag, version_label) = if pkg_version.contains("-dev") {
        ("latest".to_string(), "latest".to_string())
    } else {
        (format!("v{}", pkg_version), pkg_version.clone())
    };

    let url = format!(
        "https://github.com/avelino/chrondb/releases/download/{}/libchrondb-{}-{}.tar.gz",
        release_tag, version_label, platform
    );

    eprintln!("cargo:warning=Pre-downloading ChronDB library from {}", url);
    eprintln!("cargo:warning=Installing to {}", lib_dir.display());

    let response = ureq::get(&url).call()?;
    let mut reader = response.into_body().into_reader();

    let decoder = flate2::read::GzDecoder::new(&mut reader);
    let mut archive = tar::Archive::new(decoder);

    // Removing the temp dir first matters: an interrupted build leaves its
    // files behind, `create_dir_all` succeeds on an existing directory, and the
    // next archive would unpack alongside the leftovers.
    let temp_dir = lib_dir.join(".tmp-extract-build");
    fs::remove_dir_all(&temp_dir).ok();
    fs::create_dir_all(&temp_dir)?;
    archive.unpack(&temp_dir)?;

    fs::create_dir_all(lib_dir)?;

    // Nested layout first, flat root as the fallback, matching
    // `setup.rs::flatten_extracted_archive`.
    let nested: Vec<_> = fs::read_dir(&temp_dir)?
        .filter_map(|e| e.ok())
        .filter(|e| e.file_type().map(|t| t.is_dir()).unwrap_or(false))
        .collect();

    let mut installed = false;
    for extracted in &nested {
        let extracted_path = extracted.path();
        if !extracted_path.join("lib").is_dir() {
            continue;
        }
        for subdir in ["lib", "include"] {
            let source = extracted_path.join(subdir);
            if source.is_dir() {
                copy_dir_files(&source, lib_dir)?;
            }
        }
        installed = true;
        break;
    }

    // Some releases (e.g. macOS aarch64) ship files flat at the archive root.
    // Before this branch existed, those archives copied nothing and the build
    // still reported success.
    if !installed && temp_dir.join(lib_name).exists() {
        copy_dir_files(&temp_dir, lib_dir)?;
        installed = true;
    }

    fs::remove_dir_all(&temp_dir).ok();

    if !installed || !lib_dir.join(lib_name).exists() {
        return Err(format!("archive from {} did not contain {}", url, lib_name).into());
    }

    // Stamp last, so a failed install is never certified as current.
    write_install_stamp(lib_dir, &pkg_version, platform)?;
    Ok(())
}

/// Copies every file directly inside `source` into `dest`, ignoring
/// subdirectories.
fn copy_dir_files(source: &Path, dest: &Path) -> Result<(), Box<dyn std::error::Error>> {
    for entry in fs::read_dir(source)? {
        let entry = entry?;
        if entry.file_type().map(|t| t.is_dir()).unwrap_or(false) {
            continue;
        }
        fs::copy(entry.path(), dest.join(entry.file_name()))?;
    }
    Ok(())
}

fn main() {
    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let lib_name = get_lib_name(&target_os);

    println!("cargo:rerun-if-env-changed=CHRONDB_LIB_DIR");
    println!("cargo:rerun-if-env-changed=CHRONDB_SKIP_DOWNLOAD");

    // Skip download if explicitly requested
    if env::var("CHRONDB_SKIP_DOWNLOAD").is_ok() {
        eprintln!("cargo:warning=Skipping library download (CHRONDB_SKIP_DOWNLOAD set)");
        return;
    }

    // Check if library already exists
    let lib_dir = if let Ok(dir) = env::var("CHRONDB_LIB_DIR") {
        PathBuf::from(dir)
    } else if let Some(home_lib) = chrondb_home_lib_dir() {
        home_lib
    } else {
        eprintln!("cargo:warning=Cannot determine library location, will download at runtime");
        return;
    };

    // `CHRONDB_LIB_DIR` points at a library the operator put there, usually a
    // local build (CI does exactly this). It is not ours to judge or replace.
    let operator_supplied = env::var("CHRONDB_LIB_DIR").is_ok();
    let current = if operator_supplied {
        lib_dir.join(lib_name).exists()
    } else {
        let pkg_version = env::var("CARGO_PKG_VERSION").unwrap_or_default();
        match platform_for_target() {
            Some(platform) => stamp_matches(&lib_dir, lib_name, &pkg_version, platform),
            // Without a platform there is nothing to download, so whatever is
            // already there is the only library we will ever have.
            None => lib_dir.join(lib_name).exists(),
        }
    };

    if current {
        eprintln!(
            "cargo:warning=ChronDB library already exists at {}",
            lib_dir.display()
        );
        return;
    }

    // Try to pre-download the library
    if let Err(e) = download_library(&lib_dir) {
        eprintln!(
            "cargo:warning=Failed to pre-download library: {}. Will download at runtime.",
            e
        );
    } else {
        eprintln!("cargo:warning=ChronDB library pre-downloaded successfully");
    }
}
