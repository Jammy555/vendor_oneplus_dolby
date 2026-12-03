#!/usr/bin/env -S PYTHONPATH=../../../tools/extract-utils python3
#
# SPDX-FileCopyrightText: 2025 The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

from extract_utils.fixups_blob import (
    blob_fixup,
    blob_fixups_user_type,
)

from extract_utils.main import (
    ExtractUtils,
    ExtractUtilsModule,
)

blob_fixups: blob_fixups_user_type = {
    'vendor/bin/hw/vendor.dolby.media.c2@1.0-service': blob_fixup()
        .sig_replace('00 21 80 52', '00 28 80 52'),
    'vendor/lib64/soundfx/libswspatializer.so': blob_fixup()
        .sig_replace('83 02 00 12 84 10 1d 91 21 00 80 52 e2 03 1f 2a',
                     '23 00 80 52 84 10 1d 91 21 00 80 52 e2 03 1f 2a'),
    (
        'vendor/lib64/libcodec2_soft_ac4dec.so',
        'vendor/lib64/libcodec2_soft_ddpdec.so',
        'vendor/lib64/libcodec2_soft_dolby.so',
        'vendor/lib64/libdlbdsservice.so',
        'vendor/lib64/libdlbpreg.so',
    ): blob_fixup().replace_needed('libstagefright_foundation.so', 'libstagefright_foundation-v33.so'),
}  # fmt: skip

module = ExtractUtilsModule(
    'dolby',
    'sony',
    blob_fixups=blob_fixups,
    device_rel_path='vendor/sony/dolby',
)

if __name__ == '__main__':
    utils = ExtractUtils.device(module)
    utils.run()
