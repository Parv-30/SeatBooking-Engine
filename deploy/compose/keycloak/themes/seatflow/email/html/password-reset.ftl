<#import "template.ftl" as layout>
<@layout.actionMail accent="#66c7ff" headline=msg("passwordResetHeadline") intro=msg("passwordResetIntro")
    button=msg("passwordResetButton") link=link expiry=linkExpirationFormatter(linkExpiration) />
