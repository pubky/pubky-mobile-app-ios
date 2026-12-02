//! The read side of the social v1 data model (`pubky-social-specs`), for data migrated users publish under
//! `/pub/social/v1/`. Only what the app needs to show v1 media: which URIs name a public media file, and the type its
//! extension stands for. Nexus keeps no metadata for v1 files, so the app synthesises the file row from these
//! (web `FileNormalizer.toV1FileDetails`). Writing v1 data is not here.

use pubky_social_specs::{ParsedUri as SocialParsedUri, Resource, Visibility, MIME_TO_EXT};

/// The `{hash}.{ext}` filename of a v1 public media URI (`pubky://{owner}/pub/social/v1/files/{hash}.{ext}`), extension
/// included, as `pubky-social-specs` parses it (web `mediaFilenameFromUri`). `None` for a 0.x `pubky.app` URI (the v1
/// parser classifies it as a foreign namespace), a private file, any other object and anything the parser refuses.
#[uniffi::export]
pub fn v1_media_filename(uri: String) -> Option<String> {
    match SocialParsedUri::try_from(uri.as_str()) {
        Ok(SocialParsedUri { visibility: Visibility::Public, resource: Resource::File(filename), .. }) => Some(filename),
        _ => None,
    }
}

/// The declared type a v1 media filename's extension stands for: the text after the last `.` looked up in the reverse
/// of the specs' `MIME_TO_EXT`, first row wins (`xml` is `application/xml`), and `application/octet-stream` for
/// anything else (`bin` included). Equal to the web's `TYPE_BY_EXTENSION`.
#[uniffi::export]
pub fn media_type_for_filename(filename: String) -> String {
    let ext = filename.rsplit_once('.').map_or(filename.as_str(), |(_, ext)| ext);
    MIME_TO_EXT
        .iter()
        .find(|(_, e)| *e == ext)
        .map_or_else(|| "application/octet-stream".to_string(), |(mime, _)| (*mime).to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use pubky_social_specs::STRIP_SET;

    const OWNER: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const HASH: &str = "AKSZ57W2RFKHV1EHK007FQQ8TW";

    fn v1_public(filename: &str) -> String {
        format!("pubky://{OWNER}/pub/social/v1/files/{filename}")
    }

    #[test]
    fn v1_public_media_gives_the_raw_filename() {
        for ext in ["jpg", "png", "mp4"] {
            let filename = format!("{HASH}.{ext}");
            assert_eq!(v1_media_filename(v1_public(&filename)), Some(filename.clone()), "{ext}");
        }
    }

    #[test]
    fn anything_but_v1_public_media_gives_none() {
        let refused = [
            format!("pubky://{OWNER}/pub/pubky.app/files/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/priv/social/v1/files/{HASH}.png"),
            HASH.to_string(),
            format!("pubky://{OWNER}"),
            format!("pubky://{OWNER}/pub/pubky.app/posts/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/pub/social/v1/posts/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/pub/social/v1/files/{HASH}"),
            format!("pubky://{OWNER}/pub/social/v1/files/{HASH}.JPG"),
            format!("pubky://{OWNER}/pub/social/v2/files/{HASH}.png"),
            "https://example.com/a.png".to_string(),
            String::new(),
        ];
        for uri in refused {
            assert_eq!(v1_media_filename(uri.clone()), None, "{uri}");
        }
    }

    #[test]
    fn every_strip_set_extension_has_one_type() {
        let expected = [
            ("bin", "application/octet-stream"),
            ("css", "text/css"),
            ("csv", "text/csv"),
            ("gif", "image/gif"),
            ("html", "text/html"),
            ("jpg", "image/jpeg"),
            ("js", "application/javascript"),
            ("json", "application/json"),
            ("mp3", "audio/mpeg"),
            ("mp4", "video/mp4"),
            ("mpeg", "video/mpeg"),
            ("pdf", "application/pdf"),
            ("png", "image/png"),
            ("svg", "image/svg+xml"),
            ("txt", "text/plain"),
            ("wav", "audio/wav"),
            ("webp", "image/webp"),
            ("xml", "application/xml"),
            ("zip", "application/zip"),
        ];
        assert_eq!(expected.len(), STRIP_SET.len());
        for (ext, mime) in expected {
            assert!(STRIP_SET.contains(&ext), "{ext}");
            assert_eq!(media_type_for_filename(format!("{HASH}.{ext}")), mime, "{ext}");
        }
    }

    #[test]
    fn an_unknown_or_missing_extension_is_octet_stream() {
        assert_eq!(media_type_for_filename(format!("{HASH}.heic")), "application/octet-stream");
        assert_eq!(media_type_for_filename(format!("{HASH}.JPG")), "application/octet-stream");
        assert_eq!(media_type_for_filename(HASH.to_string()), "application/octet-stream");
        assert_eq!(media_type_for_filename("a.b.png".to_string()), "image/png", "the text after the last dot");
    }
}
