"""可选的隔离评测适配器。使用已有 E5 ONNX 和分词器，仅监听本机，不读取数据库。"""
import json
import os
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer


def load():
    root = Path(os.environ['E5_BENCH_DIR'])
    tokenizer = Tokenizer.from_file(str(root/'tokenizer.json'))
    tokenizer.enable_padding(pad_id=1, pad_token='<pad>')
    tokenizer.enable_truncation(max_length=512)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 3
    opts.inter_op_num_threads = 1
    session = ort.InferenceSession(str(root/'model_qint8_avx512_vnni.onnx'), opts,
                                   providers=['CPUExecutionProvider'])

    def encode(texts):
        tokens = tokenizer.encode_batch(texts)
        inputs = {name: np.array([getattr(row, key) for row in tokens], dtype=np.int64)
                  for name, key in [('input_ids','ids'),('attention_mask','attention_mask'),
                                    ('token_type_ids','type_ids')]}
        vectors = session.run(None, {arg.name:inputs[arg.name] for arg in session.get_inputs()})[0]
        mask = inputs['attention_mask'][:, :, None].astype(np.float32)
        pooled = (vectors*mask).sum(1)/mask.sum(1)
        return (pooled/np.linalg.norm(pooled, axis=1, keepdims=True)).tolist()
    return encode


class Adapter(BaseHTTPRequestHandler):
    def do_POST(self):
        size = int(self.headers.get('Content-Length','0'))
        if self.path != '/v1/embeddings' or not 0 < size < 65536:
            return self.send_error(400)
        query = json.loads(self.rfile.read(size))
        if query.get('model') != 'multilingual-e5-small' or not 1 <= len(query['input']) <= 32:
            return self.send_error(400)
        vectors = encode(query['input'])
        data = json.dumps({'data':[{'index':i,'embedding':v} for i,v in enumerate(vectors)]}).encode()
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


if __name__ == '__main__':
    encode = load()
    print('E5', len(encode(['query: 到达延误'])[0]), flush=True)
    HTTPServer(('127.0.0.1', 18086), Adapter).serve_forever()
