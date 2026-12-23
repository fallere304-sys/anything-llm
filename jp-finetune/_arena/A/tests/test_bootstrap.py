from jpft.bootstrap import patch_pth


def test_patch_pth_enables_site_and_adds_path():
    src = "python311.zip\n.\n\n# Uncomment to run site.main() automatically\n#import site\n"
    out = patch_pth(src, ["Lib\\site-packages"])
    lines = out.splitlines()
    assert "import site" in lines and "#import site" not in lines
    assert "Lib\\site-packages" in lines
    assert patch_pth(out, ["Lib\\site-packages"]) == out  # idempotent
