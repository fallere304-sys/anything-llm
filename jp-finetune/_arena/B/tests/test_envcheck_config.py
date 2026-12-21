from types import SimpleNamespace

from jpft import envcheck as ev
from jpft.config import JobConfig


def test_model_suitability():
    ok, msgs = ev.check_model_suitability("mamba", 1e9, 6, True)
    assert not ok and "未対応" in msgs[0]
    ok, msgs = ev.check_model_suitability("qwen2", 0.5e9, 6, True)
    assert ok and not msgs
    ok, msgs = ev.check_model_suitability("llama", 7e9, 6, True)
    assert ok and "大きすぎ" in msgs[0]
    ok, msgs = ev.check_model_suitability("llama", 3e9, 0, False)
    assert ok and msgs


def test_param_estimate():
    cfg = SimpleNamespace(hidden_size=896, num_hidden_layers=24, intermediate_size=4864,
                          num_attention_heads=14, num_key_value_heads=2, vocab_size=151936,
                          tie_word_embeddings=True)
    assert 0.45e9 < ev.estimate_params_from_config(cfg) < 0.55e9


def test_guidance_mentions_wheels():
    g = ev.torch_install_guidance("sm_61")
    assert "cu126" in g and "cu118" in g and "download.pytorch.org" in g


def test_check_environment_never_raises():
    rep = ev.check_environment()
    assert rep.device in ("cpu", "cuda")


def test_config_validate(tmp_path):
    c = JobConfig()
    assert len(c.validate()) >= 3
    m = tmp_path / "m.gguf"
    m.write_bytes(b"x")
    c = JobConfig(model_path=str(m), novel_paths=["x"], output_dir=str(tmp_path))
    assert c.validate() == []
    assert JobConfig(model_path=str(m), novel_paths=["x"], output_dir="o", overlap_tokens=999).validate()
    c2 = JobConfig.from_dict({"lora_r": 4, "unknown": 1})
    assert c2.lora_r == 4
    assert JobConfig.from_dict(__import__("json").loads(c2.to_json())) == c2
    assert (c.lora_r, c.max_seq_len, c.epochs) == (8, 512, 1.0)
