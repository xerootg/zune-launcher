package io.github.xerootg.gemstone.sources.feeds

import org.kxml2.io.KXmlParser

/** Feeds as real ones come, for tests; and what tests keep instead of files. */
object FeedCanned {
    internal fun parser() = FeedParser { KXmlParser() }

    val rss = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:content="http://purl.org/rss/1.0/modules/content/">
          <channel>
            <title>Night Shift</title>
            <itunes:author>Ann Host</itunes:author>
            <image><url>https://example.com/plain.jpg</url></image>
            <itunes:image href="https://example.com/show.jpg"/>
            <item>
              <title>Older one</title>
              <guid isPermaLink="false">ep-1</guid>
              <pubDate>Mon, 01 Jan 2024 10:00:00 GMT</pubDate>
              <enclosure url="https://cdn.example.com/1.mp3" type="audio/mpeg" length="100"/>
              <itunes:duration>1:02:03</itunes:duration>
              <description>&lt;p&gt;Plain &amp;amp; simple&lt;/p&gt;</description>
            </item>
            <item>
              <title>Newer one</title>
              <guid>ep-2</guid>
              <pubDate>Tue, 2 Jan 2024 10:00:00 +0100</pubDate>
              <enclosure url="https://cdn.example.com/2.mp3?token=secret" type="audio/mpeg"/>
              <itunes:duration>125</itunes:duration>
              <itunes:image href="https://example.com/ep2.jpg"/>
              <content:encoded><![CDATA[<p>Full notes</p><p>second</p>]]></content:encoded>
              <description>short</description>
            </item>
            <item>
              <title>Only a picture</title>
              <enclosure url="https://cdn.example.com/cover.jpg" type="image/jpeg"/>
            </item>
          </channel>
        </rss>
    """.trimIndent()

    val atom = """
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Atom Cast</title>
          <author><name>Bea Writer</name><email>bea@example.com</email></author>
          <logo>https://example.com/logo.png</logo>
          <entry>
            <title>First</title>
            <id>urn:1</id>
            <updated>2023-05-06T07:08:09Z</updated>
            <link rel="alternate" href="https://example.com/1"/>
            <link rel="enclosure" type="audio/ogg" href="https://example.com/1.ogg"/>
            <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><p>One</p><p>Two co<em>op</em>erate<br/>Three</p></div></content>
          </entry>
        </feed>
    """.trimIndent()

    /** A feed that does what feeds do: a byte order mark and spaces first, HTML entities, a repeat, no dates. */
    val messy = "﻿   \n" + """
        <?xml version="1.0"?>
        <rss><channel><title>Messy &amp; Co&nbsp;</title>
          <item><title>A&nbsp;one</title><enclosure url="http://example.com/a.mp3"/></item>
          <item><title>A again</title><enclosure url="http://example.com/a.mp3"/></item>
          <item><title>No file</title></item>
          <item><title>Media</title><media:content xmlns:media="http://search.yahoo.com/mrss/" url="http://example.com/b.m4a" medium="audio"/></item>
        </channel></rss>
    """.trimIndent()

    val laughs = """
        <?xml version="1.0"?>
        <!DOCTYPE rss [
          <!ENTITY a "aaaaaaaaaa">
          <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
          <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
        ]>
        <rss><channel><title>&c;</title></channel></rss>
    """.trimIndent()

    val external = """
        <?xml version="1.0"?>
        <!DOCTYPE rss [ <!ENTITY secret SYSTEM "file:///etc/passwd"> ]>
        <rss><channel><title>&secret;</title></channel></rss>
    """.trimIndent()

    val page = """
        <!DOCTYPE html>
        <html><head><title>Show</title>
        <link rel="stylesheet" href="/s.css">
        <link rel="alternate" type="application/rss+xml" title="Feed" href="/feed.xml">
        </head><body>hello</body></html>
    """.trimIndent()

    val html = "<html><body><p>not a feed</p></body></html>"
}

/** Texts kept in memory, as files are on the phone. */
class MemoryBlobs : Blobs {
    val texts = HashMap<String, String>()

    /** How many times anything was read and written, to prove what is left alone. */
    var reads = 0
    var writes = 0

    override fun read(name: String): String? = texts[name].also { reads++ }

    override fun has(name: String) = name in texts

    override fun names(): List<String> = texts.keys.toList()

    override fun write(name: String, text: String?) {
        writes++
        if (text == null) texts.remove(name) else texts[name] = text
    }
}
