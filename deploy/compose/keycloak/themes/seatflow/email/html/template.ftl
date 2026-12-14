<#-- Mail clients, Gmail first: tables and inline styles only, no script, style sheet, web font or remote image.
     Colours and shapes as in web/DESIGN.md; change them together with MailTemplate in services/notification. -->
<#assign display = "font-family:'Bricolage Grotesque','Helvetica Neue',Helvetica,Arial,sans-serif;font-weight:800;">
<#assign body = "font-family:'Schibsted Grotesk','Helvetica Neue',Helvetica,Arial,sans-serif;">

<#macro cell w h colour radius><td width="${w}" height="${h}" bgcolor="${colour}" style="font-size:0;line-height:0;border-radius:${radius};background-color:${colour};">&nbsp;</td></#macro>

<#macro emailLayout preheader="">
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="light">
<meta name="supported-color-schemes" content="light">
<title>SeatFlow</title>
</head>
<body style="margin:0;padding:0;background-color:#f1eee6;">
<#if preheader?has_content><div style="display:none;max-height:0;overflow:hidden;mso-hide:all;">${preheader}</div></#if>
<table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0"><tr><td align="center" bgcolor="#f1eee6" style="padding:24px 12px 40px;background-color:#f1eee6;">
<table role="presentation" width="600" cellpadding="0" cellspacing="0" border="0" style="width:100%;max-width:600px;border-collapse:separate;text-align:left;">
<tr><td style="padding:0 4px 16px;">
  <table role="presentation" cellpadding="0" cellspacing="0" border="0"><tr>
    <td style="padding-right:10px;">
      <table role="presentation" cellpadding="0" cellspacing="0" border="0" style="border-collapse:separate;">
        <tr><@cell 12 12 "#ff5436" "9px 2px 2px 2px"/><td width="2"></td><@cell 12 12 "#66c7ff" "6px"/></tr>
        <tr><td colspan="3" height="2" style="font-size:0;line-height:0;">&nbsp;</td></tr>
        <tr><td colspan="3" width="26" height="11" bgcolor="#c8f23c" style="font-size:0;line-height:0;border-radius:2px 2px 13px 13px;background-color:#c8f23c;">&nbsp;</td></tr>
      </table>
    </td>
    <td style="${display}font-size:28px;line-height:30px;color:#151311;">SeatFlow</td>
  </tr></table>
</td></tr>
<#nested>
<tr><td height="24" style="height:24px;font-size:0;line-height:0;">&nbsp;</td></tr>
<tr><td bgcolor="#151311" style="padding:26px 28px 22px;background-color:#151311;border-radius:32px 32px 32px 8px;">
  <p style="margin:0 0 10px;${body}font-size:13px;line-height:20px;color:#fcfaf5;"><b>Sent by SeatFlow.</b> ${msg("seatflowMailWhy")}</p>
  <p style="margin:0 0 10px;${body}font-size:13px;line-height:20px;color:#b8b2a8;">${msg("seatflowMailDemo")}</p>
  <div style="padding-top:8px;${display}font-size:56px;line-height:56px;letter-spacing:-1px;color:#fcfaf5;">SeatFlow</div>
</td></tr>
</table>
</td></tr></table>
</body>
</html>
</#macro>

<#-- One thing to do: a headline on a colour field, a button, and the same link as text for when a button will not do. -->
<#macro actionMail accent headline intro button link expiry>
<@emailLayout preheader=intro>
<tr><td bgcolor="${accent}" style="padding:28px 28px 30px;background-color:${accent};border-radius:32px 32px 32px 8px;">
  <h1 style="margin:0 0 12px;${display}font-size:44px;line-height:46px;letter-spacing:-1px;color:#151311;">${headline}</h1>
  <p style="margin:0 0 24px;${body}font-size:17px;line-height:26px;color:#151311;">${intro}</p>
  <table role="presentation" cellpadding="0" cellspacing="0" border="0" style="border-collapse:separate;"><tr>
    <td bgcolor="#151311" style="background-color:#151311;border-radius:999px;">
      <a href="${link}" style="display:inline-block;padding:15px 30px;border-radius:999px;${body}font-size:17px;font-weight:700;line-height:22px;color:#fcfaf5;text-decoration:none;">${button}</a>
    </td>
  </tr></table>
</td></tr>
<tr><td height="16" style="height:16px;font-size:0;line-height:0;">&nbsp;</td></tr>
<tr><td bgcolor="#fffdf8" style="padding:22px 28px;background-color:#fffdf8;border-radius:20px;">
  <p style="margin:0 0 12px;${body}font-size:15px;line-height:23px;color:#151311;">${msg("seatflowMailExpiry", expiry)}</p>
  <p style="margin:0 0 6px;${body}font-size:13px;line-height:20px;color:#5b5650;">${msg("seatflowMailFallback")}</p>
  <p style="margin:0;font-family:Consolas,Menlo,monospace;font-size:12px;line-height:18px;word-break:break-all;color:#5b5650;">${link}</p>
</td></tr>
</@emailLayout>
</#macro>
