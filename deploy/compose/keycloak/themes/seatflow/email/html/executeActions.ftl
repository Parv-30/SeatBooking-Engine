<#outputformat "plainText">
<#assign requiredActionsText><#if requiredActions??><#list requiredActions><#items as reqActionItem>${msg("requiredAction.${reqActionItem}")}<#sep>, </#sep></#items></#list></#if></#assign>
</#outputformat>
<#import "template.ftl" as layout>
<@layout.actionMail accent="#ffcf33" headline=msg("executeActionsHeadline") intro=msg("executeActionsIntro", requiredActionsText)
    button=msg("executeActionsButton") link=link expiry=linkExpirationFormatter(linkExpiration) />
