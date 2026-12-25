package com.github.thxmasj.ncpeh.treatment

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PagesTest {

  @Test
  fun `the page of the start-up tells how long it is expected to take still`() {
    assertThat(Pages.wakingUp(42, 5)).contains("About 42 seconds left.").contains("content=\"5\"")
    assertThat(Pages.wakingUp(1, 5)).contains("About 1 second left.")
    assertThat(Pages.wakingUp(0, 5)).contains("Almost there.").doesNotContain("seconds left")
  }

  @Test
  fun `a narrative keeps its text and the allowed elements, without attributes`() {
    val html = Pages.sanitize("""<div xmlns="http://www.w3.org/1999/xhtml" class="x"><p style="color:red">Asthma <b>severe</b><br/>since 2010</p><table><tbody><tr><th>Drug</th><td title="t">Salbutamol</td></tr></tbody></table></div>""")
    assertThat(html).isEqualTo("<div><p>Asthma <b>severe</b><br>since 2010</p><table><tbody><tr><th>Drug</th><td>Salbutamol</td></tr></tbody></table></div>")
  }

  @Test
  fun `a script, an event handler and a link don't survive`() {
    val html = Pages.sanitize("""<div xmlns="http://www.w3.org/1999/xhtml"><p onclick="alert(1)">Hello</p><script>alert(2)</script><a href="javascript:alert(3)">click</a><img src="https://evil.example/x.png" onerror="alert(4)"/><style>body{}</style></div>""")
    assertThat(html).isEqualTo("<div><p>Hello</p>click</div>")
    assertThat(html).doesNotContain("script").doesNotContain("onclick").doesNotContain("alert").doesNotContain("href").doesNotContain("img")
  }

  @Test
  fun `text is escaped`() {
    assertThat(Pages.sanitize("""<div xmlns="http://www.w3.org/1999/xhtml">&lt;script&gt;alert(1)&lt;/script&gt; &amp; more</div>"""))
      .isEqualTo("<div>&lt;script&gt;alert(1)&lt;/script&gt; &amp; more</div>")
  }

  @Test
  fun `a narrative which isn't well-formed, or has a DTD, is not shown`() {
    assertThat(Pages.sanitize("<div><p>unclosed</div>")).contains("can't be shown")
    assertThat(Pages.sanitize("""<!DOCTYPE div [<!ENTITY x SYSTEM "file:///etc/passwd">]><div>&x;</div>""")).contains("can't be shown")
  }
}
