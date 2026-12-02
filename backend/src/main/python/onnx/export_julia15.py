"""Export a Julia-family decision checkpoint to ONNX for ONNX Runtime (JVM).

Adapted from SupersonicLabs/Julia-1-ONNX export.py. The checkpoint directory must
contain the traceable ``julia`` package (copied from the Julia-1 repository) next to
``julia_config.json``, ``encoder/config.json`` and ``model.safetensors``. Julia-1.5
weights load into the Julia-1 module because the architecture is identical; the
hand-optimised ``julia15`` runtime is not traceable and is not used here.

Run with: python export_julia15.py <checkpoint-dir> <output.onnx>
Requires: torch (CPU is fine), transformers, safetensors, onnx, onnxscript.
"""
import argparse
import sys
from pathlib import Path

import torch


class InferenceGraph(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model.eval()

    def forward(self, input_ids, attention_mask, marker_pos, marker_mask, qtype):
        logits = self.model(input_ids, attention_mask, marker_pos, marker_mask, qtype)
        # the vendor runtime divides by the checkpoint's learned per-qtype temperature
        # (julia15/engine.py); without it probabilities are miscalibrated
        return logits / self.model.temperature[qtype].unsqueeze(-1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('checkpoint', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    sys.path.insert(0, str(args.checkpoint.resolve()))
    from julia.model import JuliaDecisionModel
    model = JuliaDecisionModel.from_pretrained(args.checkpoint, memory_map=True)
    model.eval()
    graph = InferenceGraph(model)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    inputs = (torch.ones((1, 16), dtype=torch.long),
              torch.ones((1, 16), dtype=torch.long),
              torch.tensor([[2, 4]], dtype=torch.long),
              torch.ones((1, 2), dtype=torch.bool),
              torch.zeros((1,), dtype=torch.long))
    torch.onnx.export(graph, inputs, str(args.output), opset_version=18,
                      input_names=['input_ids', 'attention_mask', 'marker_pos', 'marker_mask', 'qtype'],
                      output_names=['logits'],
                      dynamic_axes={'input_ids': {0: 'batch', 1: 'tokens'},
                                    'attention_mask': {0: 'batch', 1: 'tokens'},
                                    'marker_pos': {0: 'batch', 1: 'options'},
                                    'marker_mask': {0: 'batch', 1: 'options'},
                                    'qtype': {0: 'batch'},
                                    'logits': {0: 'batch', 1: 'options'}},
                      external_data=True, dynamo=True)
    print(args.output)


if __name__ == '__main__':
    main()
