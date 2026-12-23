import math

import pytest

from jpft.trainer import BadStepGuard, TrainingDiverged


def test_nan_loss_aborts_immediately():
    g = BadStepGuard()
    g.update(1.0)
    with pytest.raises(TrainingDiverged, match="NaN"):
        g.update(float("nan"))
    with pytest.raises(TrainingDiverged):
        BadStepGuard().update(math.inf)


def test_consecutive_skipped_steps_abort_but_isolated_skips_do_not():
    g = BadStepGuard(limit=3)
    for _ in range(10):  # isolated skips (normal GradScaler warm-up) are fine
        g.update(1.0, skipped=True)
        g.update(1.0, skipped=False)
    g.update(1.0, skipped=True)
    g.update(1.0, skipped=True)
    with pytest.raises(TrainingDiverged, match="スキップ"):
        g.update(1.0, skipped=True)
