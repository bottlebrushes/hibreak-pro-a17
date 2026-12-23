# HiBreak B&W companion apps, installed in the product image.
# The public release leaves out BigmeBwIconPack: its icons are re-rendered from Bigme's stock launcher theme.
PRODUCT_PACKAGES += \
    EinkShade \
    EinkShadePrivappPermissions \
    EinkShadeDefaultPermissions \
    LoopHabitTrackerBw

# Private builds that provide the pack (and its module in Android.bp) install it: launchers need it for icon outlines.
ifneq ($(wildcard vendor/hibreak/mods/prebuilt/bigme-bw-iconpack.apk),)
PRODUCT_PACKAGES += BigmeBwIconPack
endif
