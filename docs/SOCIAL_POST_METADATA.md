# Social posting metadata

New final-video sidecars include a version-specific socialPostMetadata package. It is transferred with existing completion provenance. The controller reads only the archived version, never the current story cluster. The posting panel is available on completed board entries and archive videos; it does not approve publication or change safety settings.

Publication dates are stored separately from the existing RSS age-filter timestamps. Original RSS/Atom publication calendar dates are preserved; missing, invalid, updated-only and legacy dates remain unavailable. Source rows now retain article IDs, canonical URLs and authors. URLs are restricted to HTTP(S); known tracking keys are ignored for deduplication. Standard source citations identify production inputs, not verified claim-by-claim usage. Framing cites the analyzed article; meme captions identify satire and cite saved evidence. Wire republication is not independently verified.

Default format: Publisher, "Original headline" (Nov. 28, 2026). Compact text omits links; full text includes links. Operator-configured 150/2200 character limits are not verified platform limits. Essential citations are retained if oversized and metadata is marked not ready. The platform creator AIGC label and all existing publication gates still apply.

Settings: socialPostMetadataEnabled, socialPostTitleSourceAttribution, socialPostCitationFormat, socialPostTitleMaxLength, socialPostDescriptionMaxLength, socialPostMaxHashtags, socialPostHashtagsEnabled, socialPostEngagementQuestionEnabled, socialPostBrandHashtags (comma-separated). No paid services or extra inference.

Version endpoint (existing controller authentication): GET /api/social-posting?versionId=ENCODED_VERSION previews saved or recoverable metadata; POST rebuilds only that version's controller archive metadata. GET /api/social-posting?backfill=true previews missing packages; POST with the same query explicitly saves missing packages. Backfill is idempotent and skips existing packages; it does not regenerate media or change upload records. Historical recovery requires saved completion provenance; absent evidence is reported, never invented. Controller state is authoritative for regenerated packages; existing disk MP4 sidecars are not rewritten by backfill.

Rebuild/restart controller and workers to use the new feature. Run autonewsroller.posting.SocialPostMetadataSelfTest; the existing Windows/Linux CI invokes it. Physical GPU acceptance and browser testing must be verified separately.
