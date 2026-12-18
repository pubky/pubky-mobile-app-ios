//! What the composer needs beyond `create_*`: an article's `content` envelope and a post rebuilt under
//! its own id (an edit). Both mirror what the web does; `edit_post` builds the 0.x post (`legacy_v0`), and only the
//! Swift contract tests call it, as the app edits v1 posts (`v1_edit_post`).

use pubky_social_specs::legacy_v0::{
    post_uri_builder,
    traits::{HasIdPath, Validatable},
    PubkyAppPost, PubkyAppPostEmbed, PubkyId,
};

use crate::{post_kind, to_json, SpecsError, SpecsObject, SpecsPostEmbed};

/// The article envelope the web stringifies (`buildArticleContent`): `title` then `body`, the web's
/// object-literal order.
#[derive(serde::Serialize)]
struct ArticleJson<'a> {
    title: &'a str,
    body: &'a str,
}

/// JavaScript's `String.prototype.trim`: Rust's White_Space minus U+0085 (JavaScript keeps it), plus U+FEFF
/// (JavaScript trims it).
fn js_trim(value: &str) -> &str {
    value.trim_matches(|c: char| c == '\u{FEFF}' || (c.is_whitespace() && c != '\u{85}'))
}

/// The `content` of a `long` post (web `buildArticleContent`): `{"title":…,"body":…}`, each trimmed as
/// JavaScript trims. serde_json escapes like `JSON.stringify` for any Rust string: `\"`, `\\`, `\b\f\n\r\t`,
/// other control characters as lower-case `\u00xx`, nothing else.
#[uniffi::export]
pub fn article_content(title: String, body: String) -> String {
    let envelope = ArticleJson { title: js_trim(&title), body: js_trim(&body) };
    // Two strings cannot fail to serialize; the empty envelope keeps this infallible for Swift.
    serde_json::to_string(&envelope).unwrap_or_else(|_| String::from("{}"))
}

/// The post `post_id` rebuilt with `content`, under its own id, path and URL: web `PubkySpecsBuilder.editPost`
/// over `PostNormalizer.toEdit`. The other fields are the stored post's, sanitized and validated again.
/// `kind` and `embed.kind` are one of short|long|image|video|link|file|collection.
#[allow(clippy::too_many_arguments)]
#[uniffi::export]
pub fn edit_post(
    author: String,
    post_id: String,
    content: String,
    kind: String,
    parent: Option<String>,
    embed: Option<SpecsPostEmbed>,
    attachments: Option<Vec<String>>,
    lock: Option<String>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let kind = post_kind(&kind)?;
    let embed = match embed {
        Some(embed) => Some(PubkyAppPostEmbed { kind: post_kind(&embed.kind)?, uri: embed.uri }),
        None => None,
    };
    let post = PubkyAppPost::new_with_lock(content, kind, parent, embed, attachments, lock);
    post.validate(Some(&post_id))?;
    Ok(SpecsObject {
        path: PubkyAppPost::create_path(&post_id),
        url: post_uri_builder(author, post_id.clone()),
        json: to_json(&post)?,
        id: post_id,
    })
}

#[cfg(test)]
mod composer_tests {
    use super::*;
    use crate::{create_post, file_uri, post_uri};

    const AUTHOR: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";

    fn json(text: &str) -> serde_json::Value {
        serde_json::from_str(text).unwrap()
    }

    #[test]
    fn article_content_is_the_webs_json() {
        // JSON.stringify({ title: 'A "T"', body: 'x\\y' }) after trimming.
        assert_eq!(
            article_content(" A \"T\" ".into(), "\n x\\y\n".into()),
            r#"{"title":"A \"T\"","body":"x\\y"}"#
        );
        assert_eq!(
            article_content("t".into(), "a\u{1}b\u{1f}".into()),
            r#"{"title":"t","body":"a\u0001b\u001f"}"#,
            "control characters are lower-case \\u00xx"
        );
        assert_eq!(
            article_content("t".into(), "a\tb\u{8}\u{c}\r\n.".into()),
            r#"{"title":"t","body":"a\tb\b\f\r\n."}"#,
            "the short escapes JSON.stringify uses"
        );
        assert_eq!(
            article_content("héllo 🎉".into(), "/ \u{2028} é".into()),
            "{\"title\":\"héllo 🎉\",\"body\":\"/ \u{2028} é\"}",
            "nothing else is escaped, not even U+2028"
        );
        assert!(article_content("B".into(), "A".into()).starts_with(r#"{"title":"B""#), "title first");
    }

    #[test]
    fn article_content_trims_like_javascript() {
        // JavaScript trims U+FEFF, U+3000 and U+2028 but keeps U+0085, the reverse of Rust's `str::trim` for
        // U+FEFF and U+0085.
        assert_eq!(
            article_content("\u{FEFF}\u{3000}T\u{2028}".into(), "\u{85}b\u{FEFF}".into()),
            "{\"title\":\"T\",\"body\":\"\u{85}b\"}"
        );
        assert_eq!(article_content("  ".into(), "".into()), r#"{"title":"","body":""}"#);
    }

    #[test]
    fn edit_post_keeps_the_id_path_and_url() {
        let created = create_post(AUTHOR.into(), "old".into(), "short".into(), None, None, None).unwrap();
        let edited = edit_post(
            AUTHOR.into(),
            created.id.clone(),
            " new ".into(),
            "short".into(),
            None,
            None,
            None,
            None,
        )
        .unwrap();
        assert_eq!(edited.id, created.id);
        assert_eq!(edited.path, created.path);
        assert_eq!(edited.url, created.url);
        let mut expected = json(&created.json);
        expected["content"] = "new".into();
        assert_eq!(json(&edited.json), expected, "only the (trimmed) content changed");
        assert_eq!(json(&edited.json)["kind"], "short");
    }

    #[test]
    fn edit_post_keeps_parent_embed_attachments_and_lock() {
        let created = create_post(AUTHOR.into(), "old".into(), "short".into(), None, None, None).unwrap();
        let parent = post_uri(AUTHOR.into(), "0034A0X7NJ52G".into());
        let original = post_uri(AUTHOR.into(), "0034A0X7NJ52H".into());
        let file = file_uri(AUTHOR.into(), "0035Q4D3H1SF0".into());
        let lock = format!("pubky://{AUTHOR}/pub/locks/abc");
        let edited = edit_post(
            AUTHOR.into(),
            created.id.clone(),
            "new".into(),
            "image".into(),
            Some(parent.clone()),
            Some(SpecsPostEmbed { uri: original.clone(), kind: "long".into() }),
            Some(vec![file.clone()]),
            Some(lock.clone()),
        )
        .unwrap();
        let value = json(&edited.json);
        assert_eq!(value["content"], "new");
        assert_eq!(value["kind"], "image");
        assert_eq!(value["parent"], parent);
        assert_eq!(value["embed"]["uri"], original);
        assert_eq!(value["embed"]["kind"], "long");
        assert_eq!(value["attachments"][0], file);
        assert_eq!(value["lock"], lock);

        let plain = edit_post(AUTHOR.into(), created.id, "new".into(), "short".into(), None, None, None, None).unwrap();
        assert!(json(&plain.json).get("lock").is_none(), "an unlocked post stays without a lock field");
    }

    #[test]
    fn edit_post_validates_like_specs() {
        let id = create_post(AUTHOR.into(), "old".into(), "short".into(), None, None, None).unwrap().id;
        let edit = |id: &str, content: String, kind: &str| {
            edit_post(AUTHOR.into(), id.into(), content, kind.into(), None, None, None, None)
        };
        assert!(edit(&id, "new".into(), "short").is_ok());
        assert!(edit(&id, "  ".into(), "short").is_err(), "no content, no embed, no attachments");
        assert!(edit(&id, "[DELETED]".into(), "short").is_err(), "the reserved tombstone content");
        assert!(edit(&id, "x".repeat(2001), "short").is_err(), "short content past 2000");
        assert!(edit(&id, "x".repeat(2000), "short").is_ok());
        assert!(edit(&id, "x".repeat(50_001), "long").is_err(), "long content past 50 000");
        assert!(edit(&id, "x".repeat(49_999), "long").is_ok());
        assert!(edit(&id, "new".into(), "nope").is_err(), "an unknown kind");
        assert!(edit("not-an-id", "new".into(), "short").is_err(), "a malformed id");
        assert!(edit("0000000000000", "new".into(), "short").is_err(), "an id dated before 2024-10-01");
        assert!(
            edit_post("not-a-pubky".into(), id, "new".into(), "short".into(), None, None, None, None).is_err(),
            "a bad author"
        );
    }

    #[test]
    fn edit_post_accepts_an_empty_text_with_an_embed_or_files() {
        let id = create_post(AUTHOR.into(), "old".into(), "short".into(), None, None, None).unwrap().id;
        let original = post_uri(AUTHOR.into(), "0034A0X7NJ52G".into());
        let embed = Some(SpecsPostEmbed { uri: original, kind: "short".into() });
        assert!(edit_post(AUTHOR.into(), id.clone(), "".into(), "short".into(), None, embed, None, None).is_ok());
        let file = file_uri(AUTHOR.into(), "0035Q4D3H1SF0".into());
        assert!(edit_post(AUTHOR.into(), id, "".into(), "image".into(), None, None, Some(vec![file]), None).is_ok());
    }
}
