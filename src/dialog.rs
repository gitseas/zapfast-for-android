//! The platform file dialogs.
//!
//! Android has no dialog of its own to open from Rust: it hands the request
//! to the system's document picker, which answers in the activity.

#[cfg(not(target_os = "android"))]
pub struct FileDialog(rfd::FileDialog);

/// Android's picker takes one MIME type instead of a list of extensions, so
/// the filter the caller asks for becomes that type.
#[cfg(target_os = "android")]
pub struct FileDialog {
    mime: String,
}

/// The MIME type a list of extensions asks for.
#[cfg(target_os = "android")]
fn mime_for(extensions: &[&str]) -> String {
    let all_in = |set: &[&str]| {
        !extensions.is_empty()
            && extensions
                .iter()
                .all(|extension| set.contains(&extension.to_ascii_lowercase().as_str()))
    };
    if all_in(&["jpg", "jpeg", "png", "webp", "gif"]) {
        "image/*".to_owned()
    } else if all_in(&["wav", "mp3", "ogg", "oga"]) {
        "audio/*".to_owned()
    } else if all_in(&["mp4", "mov", "3gp"]) {
        "video/*".to_owned()
    } else if all_in(&["wastickers", "zip"]) {
        "application/zip".to_owned()
    } else {
        "*/*".to_owned()
    }
}

impl Default for FileDialog {
    fn default() -> Self {
        Self::new()
    }
}

impl FileDialog {
    pub fn new() -> Self {
        #[cfg(not(target_os = "android"))]
        {
            Self(rfd::FileDialog::new())
        }
        #[cfg(target_os = "android")]
        {
            Self {
                mime: "*/*".to_owned(),
            }
        }
    }

    #[cfg(not(target_os = "android"))]
    pub fn set_title(self, title: impl Into<String>) -> Self {
        Self(self.0.set_title(title))
    }

    #[cfg(not(target_os = "android"))]
    pub fn add_filter(self, name: impl Into<String>, extensions: &[&str]) -> Self {
        Self(self.0.add_filter(name, extensions))
    }

    #[cfg(not(target_os = "android"))]
    pub fn set_file_name(self, name: impl Into<String>) -> Self {
        Self(self.0.set_file_name(name))
    }

    #[cfg(not(target_os = "android"))]
    pub fn set_directory(self, path: impl AsRef<std::path::Path>) -> Self {
        Self(self.0.set_directory(path))
    }

    #[cfg(target_os = "android")]
    pub fn set_title(self, _title: impl Into<String>) -> Self {
        self
    }

    #[cfg(target_os = "android")]
    pub fn add_filter(self, _name: impl Into<String>, extensions: &[&str]) -> Self {
        Self {
            mime: mime_for(extensions),
        }
    }

    #[cfg(target_os = "android")]
    pub fn set_file_name(self, _name: impl Into<String>) -> Self {
        self
    }

    #[cfg(target_os = "android")]
    pub fn set_directory(self, _path: impl AsRef<std::path::Path>) -> Self {
        self
    }

    pub fn pick_file(self) -> Option<std::path::PathBuf> {
        #[cfg(not(target_os = "android"))]
        {
            self.0.pick_file()
        }
        #[cfg(target_os = "android")]
        {
            crate::android::pick_documents(&self.mime, false)
                .into_iter()
                .next()
        }
    }

    pub fn pick_files(self) -> Vec<std::path::PathBuf> {
        #[cfg(not(target_os = "android"))]
        {
            self.0.pick_files().unwrap_or_default()
        }
        #[cfg(target_os = "android")]
        {
            crate::android::pick_documents(&self.mime, true)
        }
    }

    /// Android's folder picker answers with a tree the app may only write
    /// through its content resolver, which the callers here do not use yet.
    pub fn pick_folder(self) -> Option<std::path::PathBuf> {
        #[cfg(not(target_os = "android"))]
        {
            self.0.pick_folder()
        }
        #[cfg(target_os = "android")]
        {
            let _ = self;
            None
        }
    }

    /// Saving to a document the user chooses needs a content resolver too.
    pub fn save_file(self) -> Option<std::path::PathBuf> {
        #[cfg(not(target_os = "android"))]
        {
            self.0.save_file()
        }
        #[cfg(target_os = "android")]
        {
            let _ = self;
            None
        }
    }
}
