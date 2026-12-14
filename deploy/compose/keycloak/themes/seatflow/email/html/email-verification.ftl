<#import "template.ftl" as layout>
<@layout.actionMail accent="#c8f23c" headline=msg("emailVerificationHeadline") intro=msg("emailVerificationIntro")
    button=msg("emailVerificationButton") link=link expiry=linkExpirationFormatter(linkExpiration) />
