// Android temporal stereo and incremental Gaussian seed map.
// Input poses follow COLMAP world -> camera. No calibration from compass/yaw.
#include <sys/resource.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <fstream>
#include <iostream>
#include <map>
#include <opencv2/calib3d.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <set>
#include <string>
#include <unordered_map>
#include <vector>
using namespace std;
using namespace cv;
using R3 = Matx33d;
using V = Vec3d;
using Clock = chrono::steady_clock;

namespace {
void check(bool condition) {
  if (!condition) throw runtime_error("invalid live input");
}
template <class T>
T readVal(istream& in) {
  T x;
  check(bool(in.read(reinterpret_cast<char*>(&x), sizeof(x))));
  return x;
}
template <class T>
void put(ostream& out, T x) {
  out.write(reinterpret_cast<const char*>(&x), sizeof(x));
}
float beFloat(istream& input) {
  uint32_t word = __builtin_bswap32(readVal<uint32_t>(input));
  float value;
  memcpy(&value, &word, sizeof(value));
  check(isfinite(value));
  return value;
}
void checkName(const string& s) {
  check(!s.empty() && s.size() < 128 &&
        s.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWX"
                            "YZ0123456789._-") == string::npos &&
        s != "." && s != "..");
}
struct View {
  string name;
  Mat bgr, gray;
  Size size;
  R3 K, R;
  V t, C;
  int index = 0;
  double radial = 0;
  void setPose(double x, double y, double z, double w) {
    check(abs(x * x + y * y + z * z + w * w - 1) < 0.001 && norm(t) < 1e6);
    R = R3(1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
           2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
           2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y));
    C = -(R.t() * t);
  }
  void load(const string& root) {
    checkName(name);
    check(size.width >= 128 && size.height >= 96 && size.width <= 8192 &&
          size.height <= 8192);
    int d = max(size.width, size.height);
    check(K(0, 0) > d * .1 && K(1, 1) > d * .1 && K(0, 0) < d * 8 &&
          K(1, 1) < d * 8 && K(0, 2) > 0 && K(0, 2) < size.width &&
          K(1, 2) > 0 && K(1, 2) < size.height);
    int factor = d >= 2560 ? 8 : d >= 1280 ? 4 : d >= 640 ? 2 : 1;
    int flags = factor == 8   ? IMREAD_REDUCED_COLOR_8
                : factor == 4 ? IMREAD_REDUCED_COLOR_4
                : factor == 2 ? IMREAD_REDUCED_COLOR_2
                              : IMREAD_COLOR;
    Mat src = imread(root + name, flags | IMREAD_IGNORE_ORIENTATION);
    check(abs(src.cols * factor - size.width) < factor &&
          abs(src.rows * factor - size.height) < factor);
    double f = min(1., 320. / d);
    Size target(cvRound(size.width * f), cvRound(size.height * f));
    resize(src, bgr, target, 0, 0, INTER_AREA);

    for (int i = 0; i < 2; i++) {
      double s = i ? double(target.height) / size.height
                   : double(target.width) / size.width;
      K(i, i) *= s;
      K(i, 2) = (K(i, 2) + .5) * s - .5;
    }
    if (radial != 0) {
      Mat rectified;
      undistort(bgr, rectified, K, Vec4d(radial, 0, 0, 0));
      bgr = rectified;
    }
    cvtColor(bgr, gray, COLOR_BGR2GRAY);
    size = target;
  }
};
View readPose(string name) {
  View v;
  v.name = name;
  checkName(name);
  ifstream p(name + ".pose", ios::binary);
  p.seekg(12);
  v.size.width = __builtin_bswap32(readVal<uint32_t>(p));
  v.size.height = __builtin_bswap32(readVal<uint32_t>(p));
  v.K = R3::eye();
  v.K(0, 0) = beFloat(p);
  v.K(1, 1) = beFloat(p);
  v.K(0, 2) = beFloat(p);
  v.K(1, 2) = beFloat(p);
  double x = beFloat(p), y = beFloat(p), z = beFloat(p), w = beFloat(p);
  for (double& k : v.t.val) k = beFloat(p);
  v.setPose(x, y, z, w);
  v.load("");
  return v;
}

// Four Jacobi steps for sum c_i(d_i-m_i)^2 + lambda sum w_ij(d_i-d_j)^2.
// Never fill holes across occlusions or promote an invalid match.
Mat1f smoothDisparity(const Mat1b& im, const Mat1f& raw, const Mat1f& conf) {
  Mat1f dx(im.size(), 0.f), dy(im.size(), 0.f);
  auto edge = [](int a, int b) {
    float d = (a - b) / 12.f;
    return .55f / (1 + d * d);
  };
  for (int y = 1; y < im.rows - 1; y++)
    for (int x = 1; x < im.cols - 1; x++)
      if (conf(y, x) > 0) {
        if (conf(y, x + 1) > 0 && abs(raw(y, x) - raw(y, x + 1)) < 1.5f)
          dx(y, x) = edge(im(y, x), im(y, x + 1));
        if (conf(y + 1, x) > 0 && abs(raw(y, x) - raw(y + 1, x)) < 1.5f)
          dy(y, x) = edge(im(y, x), im(y + 1, x));
      }
  Mat1f curr = raw.clone(), next = raw.clone();
  for (int k = 0; k < 4; k++) {
    for (int y = 1; y < im.rows - 1; y++)
      for (int x = 1; x < im.cols - 1; x++) {
        float c = conf(y, x);
        if (c <= 0) continue;
        float l = dx(y, x - 1), r = dx(y, x), u = dy(y - 1, x), b = dy(y, x);
        next(y, x) = (c * raw(y, x) + l * curr(y, x - 1) + r * curr(y, x + 1) +
                      u * curr(y - 1, x) + b * curr(y + 1, x)) /
                     (c + l + r + u + b);
      }
    swap(curr, next);
  }
  return curr;
}

struct Seed {
  V xyz, color;  // normalized scene units and BGR
  double radius = 0;
  int first = 0, last = 0, hits = 1, checks = 0, seen = -1;
  double confidence = 0, alpha = .45, second = 0;
  bool strong = false;
  bool valid() const {
    return checks >= 1 && alpha > .26 && (strong || (hits >= 2 && checks >= 2));
  }
  double importance() const {
    return .5 * second / pow(max(.001, 1 - alpha), 2);
  }
};
constexpr int CAP = 26000;
struct Map3D {
  vector<Seed> seeds;
  unordered_map<long long, int> voxels;
  vector<View> recent;
  vector<V> centers;
  bool preview = false;
  vector<uchar> thumbnail;
  vector<string> frames;
  int pairs = 0, weak = 0, skips = 0, pruned = 0;
  double scale = 1;
  static long long cell(V p) {
    long long key = 0;
    for (double a : p.val) key = key * 65536 + int(floor(a / .015)) + 32768;
    return key;
  }
  void fuse(V p, V color, double rad, float confidence, int current) {
    if (!(norm(p) < 100)) return;
    auto key = cell(p);
    auto it = voxels.find(key);
    if (it == voxels.end()) {
      if (seeds.size() >= CAP) return;
      Seed s;
      s.xyz = p;
      s.color = color;
      s.radius = rad;
      s.confidence = confidence;
      s.first = s.last = current;
      s.strong = confidence >= .62;
      if (!s.strong) weak++;
      voxels[key] = seeds.size();
      seeds.push_back(s);
    } else {
      Seed& s = seeds[it->second];
      if (s.last == current || norm(color - s.color) > 52) return;
      double w = confidence / (confidence + s.confidence);
      s.xyz += (p - s.xyz) * w;
      s.color += (color - s.color) * w;
      s.confidence += confidence;
      s.hits++;
      s.last = current;
      s.strong |= confidence >= .62;
    }
  }
  // Tile-free, front-to-back alpha compositing at half the stereo resolution.
  // Only a later independent view can confirm a seed. Replay updates
  // appearance.
  double render(const View& v, bool replay) {
    struct Hit {
      float z, u, w, r;
      int id;
    };
    vector<Hit> hits;
    Size size(v.size.width / 2, v.size.height / 2);
    Mat1f alpha(size, 0.f);
    Mat3f rgb(size, Vec3f());
    for (int i = 0; i < int(seeds.size()); i++) {
      auto& s = seeds[i];
      V q = v.R * s.xyz + v.t;
      if (q[2] < .12 || q[2] > 15) continue;
      V uv = v.K * q;
      float u = uv[0] / q[2] * .5, y = uv[1] / q[2] * .5;
      if (u < 1 || y < 1 || u >= size.width - 1 || y >= size.height - 1)
        continue;
      float r = clamp(float(s.radius * v.K(0, 0) * .5 / q[2]), .5f, 2.f);
      hits.push_back({float(q[2]), u, y, r, i});
    }
    sort(hits.begin(), hits.end(),
         [](const Hit& a, const Hit& b) { return a.z < b.z; });
    for (const auto& h : hits) {
      Seed& s = seeds[h.id];
      const int cx = cvRound(h.u), cy = cvRound(h.w);
      float trans = 1 - alpha(cy, cx);
      V sample = v.bgr.at<Vec3b>(cy * 2, cx * 2);
      V diff = sample - s.color;
      double error = norm(diff);
      for (int y = max(0, cy - 2); y <= min(size.height - 1, cy + 2); y++)
        for (int x = max(0, cx - 2); x <= min(size.width - 1, cx + 2); x++) {
          float d = (x - h.u) * (x - h.u) + (y - h.w) * (y - h.w);
          float weight =
              (1 - alpha(y, x)) * s.alpha * expf(-.5f * d / (h.r * h.r));
          rgb(y, x) += Vec3f(s.color) * weight;
          alpha(y, x) += weight;
        }
      if (trans < .25 || s.last == v.index) continue;
      if (!replay && s.seen != v.index && error < 42 &&
          norm(v.C - centers[s.last - 1]) > .02 &&
          (s.seen < 1 || norm(v.C - centers[s.seen - 1]) > .02)) {
        s.checks++;
        s.seen = v.index;
      }
      // Local logit gradient of compositing loss, with a conservative
      // grey background prior. This proxy is only used for weak seeds.
      V residual =
          (V(rgb(cy, cx)) + V::all(128) * (1 - alpha(cy, cx)) - sample) / 255.;
      double g = residual.dot((s.color - V::all(128)) / 255.) * trans *
                 s.alpha * (1 - s.alpha);
      s.second = .95 * s.second + .05 * g * g;
      double a = s.alpha;
      s.alpha =
          clamp(a - 0.08 * g / sqrt(s.second + 1e-5) * a * (1 - a), .08, .9);
      if (error < 45) s.color += diff * (replay ? .04 : .16) * trans;
    }
    if (preview && !replay && !hits.empty()) {
      // Display normalized color only where the splats cover the image.
      Mat3b image(size, Vec3b(25, 19, 15));
      for (int y = 0; y < size.height; ++y)
        for (int x = 0; x < size.width; ++x)
          if (alpha(y, x) > .05f)
            image(y, x) = Vec3b(rgb(y, x) / max(.24f, alpha(y, x)));
      imencode(".jpg", image, thumbnail, {IMWRITE_JPEG_QUALITY, 78});
    }
    return 1. - double(countNonZero(alpha < .05)) / alpha.total();
  }

  bool stereo(const View& a, const View& b) {
    R3 rel = b.R * a.R.t();
    V t = b.t - rel * a.t;
    Mat r1, r2, p1, p2, q;
    stereoRectify(a.K, noArray(), b.K, noArray(), a.size, rel, t, r1, r2, p1,
                  p2, q, CALIB_ZERO_DISPARITY, 0);
    bool vertical = abs(p2.at<double>(1, 3)) > abs(p2.at<double>(0, 3));
    int axis = vertical ? 1 : 0;
    bool reverse = p2.at<double>(axis, 3) > 0;
    double focal = p1.at<double>(0, 0);
    if (!(focal > 0 && focal < 1.6 * a.K(0, 0))) return false;
    const View& left = reverse ? b : a;
    R3 unrotate = left.R.t() * R3(reverse ? r2 : r1).t();
    auto warp = [&](const View& v, Mat r, Mat p, Mat& gray, Mat* colors) {
      Mat mx, my;
      initUndistortRectifyMap(v.K, noArray(), r, p, v.size, CV_16SC2, mx, my);
      auto make = [&](const Mat& src, Mat& dest) {
        remap(src, dest, mx, my, INTER_LINEAR);
        if (vertical) transpose(dest, dest);
      };
      make(v.gray, gray);
      if (colors) make(v.bgr, *colors);
    };
    Mat l, r, colors;
    warp(a, r1, p1, reverse ? r : l, reverse ? nullptr : &colors);
    warp(b, r2, p2, reverse ? l : r, reverse ? &colors : nullptr);
    if (l.cols < 96) return false;
    constexpr int D = 32;
    auto disparity = [&](Mat first, Mat second, int minDisp) {
      Mat1s out;
      StereoSGBM::create(minDisp, D, 5, 8 * 25, 32 * 25, 1, 31, 10, 25, 1,
                         StereoSGBM::MODE_SGBM)
          ->compute(first, second, out);
      return out;
    };
    Mat1s dl = disparity(l, r, 0), dr = disparity(r, l, 1 - D);
    Mat1f conf(l.size(), 0.f), raw(l.size(), 0.f);
    for (int y = 2; y < l.rows - 2; y++)
      for (int x = D; x < l.cols - 2; x++) {
        float d = dl(y, x) / 16.f;
        if (d < 2.5 || d > D - 2) continue;
        int u = cvRound(x - d);
        if (dr(y, u) <= -16 * D) continue;
        float lr = abs(d + dr(y, u) / 16.f);
        if (lr > 1) continue;
        int diff = abs(l.at<uchar>(y, x) - r.at<uchar>(y, u));
        int grad = abs(l.at<uchar>(y, x + 1) - l.at<uchar>(y, x - 1)) +
                   abs(l.at<uchar>(y + 1, x) - l.at<uchar>(y - 1, x));
        if (diff > 26 || grad < 6) continue;
        conf(y, x) =
            min(1.f, grad / 24.f) * (1 - lr * .65f) * (1 - diff / 40.f);
        if (conf(y, x) < .18f) conf(y, x) = 0;
        raw(y, x) = d;
      }
    Mat1f disp = smoothDisparity(l, raw, conf);
    double bf = abs(p2.at<double>(axis, 3));
    // Stagger sample locations so adjacent pairs cover different rays.
    int step = max(4, int(sqrt(double(l.total()) / 1200)));
    for (int y = 2 + (b.index % step); y < l.rows - 2; y += step)
      for (int x = D + (b.index * 3 % step); x < l.cols - 2; x += step) {
        float c = conf(y, x);
        if (c <= 0) continue;
        double z = bf / disp(y, x);
        if (z < .18 || z > 9) continue;
        V ray((vertical ? y : x) - p1.at<double>(0, 2),
              (vertical ? x : y) - p1.at<double>(1, 2), focal);
        V world = left.C + unrotate * (ray * (z / focal));
        fuse(world, colors.at<Vec3b>(y, x), z / focal * 2.1, c, b.index);
      }
    return true;
  }
  void push(View v) {
    v.index = int(frames.size()) + 1;
    frames.push_back(v.name);
    v.C /= scale;
    centers.push_back(v.C);
    v.t /= scale;
    const View* best = nullptr;
    double cost = 1e9;
    for (auto& other : recent) {
      if (other.size != v.size) continue;
      V delta = v.R * (other.C - v.C);
      double side = hypot(delta[0], delta[1]);
      double angle = acos(clamp((trace(v.R * other.R.t()) - 1) * .5, -1., 1.));
      if (side < .032 || side > .27 || abs(delta[2]) > side * .65 ||
          angle > .32)
        continue;
      double score = abs(side - .083) + .16 * angle;
      if (score < cost) {
        best = &other;
        cost = score;
      }
    }
    double coverage = render(v, false);
    if (best && coverage < .94 && seeds.size() < CAP && pairs < 40 &&
        stereo(*best, v))
      pairs++;
    else
      skips++;
    if (!recent.empty() && !seeds.empty() && v.index % 3 == 0)
      render(recent[(v.index * 7u) % recent.size()], true);
    if (recent.size() == 6) recent.erase(recent.begin());
    recent.push_back(std::move(v));
  }
  vector<Seed> select() {
    vector<Seed> out;
    for (auto& s : seeds)
      if (s.valid()) out.push_back(s);
    // One-shot importance test only for uncertain multi-pair candidates.
    // Never cull more than 5% of validated seeds in this pass.
    sort(out.begin(), out.end(), [](const Seed& a, const Seed& b) {
      return a.importance() < b.importance();
    });
    size_t n = out.size(), drop = 0;
    for (size_t i = 0; i < n; i++) {
      if (i < n / 5 && !out[i].strong && drop < n / 20)
        drop++;
      else if (drop)
        out[i - drop] = out[i];
    }
    pruned = drop;
    out.resize(n - drop);
    // Uniform downsample after selection. Avoid favoring high contrast
    // surfaces.
    if (out.size() > 12000) {
      size_t total = out.size();
      for (size_t i = 0; i < 12000; i++) out[i] = out[i * total / 12000];
      out.resize(12000);
    }
    return out;
  }
};

// AR uses PINHOLE. Handle SIMPLE_RADIAL as well for older SfM exports.
vector<View> cameras() {
  ifstream cam("sparse/0/cameras.bin", ios::binary),
      im("sparse/0/images.bin", ios::binary);
  map<int, View> models;
  auto n = readVal<uint64_t>(cam);
  check(n > 0 && n <= 512);
  for (size_t i = 0; i < n; i++) {
    int id = readVal<int>(cam);
    int model = readVal<int>(cam);
    check(model == 1 || model == 2);
    View& v = models[id];
    v.size.width = readVal<uint64_t>(cam);
    v.size.height = readVal<uint64_t>(cam);
    v.K = R3::eye();
    v.K(0, 0) = readVal<double>(cam);
    v.K(1, 1) = model == 1 ? readVal<double>(cam) : v.K(0, 0);
    v.K(0, 2) = readVal<double>(cam);
    v.K(1, 2) = readVal<double>(cam);
    if (model == 2) v.radial = readVal<double>(cam);
    check(abs(v.radial) < 2);
  }
  vector<View> views;
  n = readVal<uint64_t>(im);
  check(n >= 8 && n <= 512);
  for (size_t i = 0; i < n; i++) {
    readVal<int>(im);
    double w = readVal<double>(im), x = readVal<double>(im),
           y = readVal<double>(im), z = readVal<double>(im);
    V t;
    for (auto& a : t.val) a = readVal<double>(im);
    View v = models.at(readVal<int>(im));
    v.t = t;
    v.setPose(x, y, z, w);
    getline(im, v.name, '\0');
    checkName(v.name);
    auto k = readVal<uint64_t>(im);
    check(k < 1000000);
    im.seekg(24 * k, ios::cur);
    views.push_back(v);
  }
  sort(views.begin(), views.end(),
       [](auto& a, auto& b) { return a.name < b.name; });
  return views;
}
constexpr uint32_t MAGIC = 0x22325347;
void stream() {
  Map3D m;
  m.preview = true;
  string name;
  while (getline(cin, name)) {
    auto start = Clock::now();
    check(m.frames.size() < 256);
    m.thumbnail.clear();
    m.push(readPose(name));
    int count = count_if(m.seeds.begin(), m.seeds.end(),
                         [](const Seed& s) { return s.valid(); });
    cout << m.pairs << " " << count << " "
         << chrono::duration_cast<chrono::milliseconds>(Clock::now() - start)
                .count()
         << " " << m.thumbnail.size() << '\n';
    if (!m.thumbnail.empty())
      cout.write(reinterpret_cast<const char*>(m.thumbnail.data()),
                 m.thumbnail.size());
    cout.flush();
  }
  auto seeds = m.select();
  if (seeds.size() < 32) return;
  ofstream file("live.tmp", ios::binary);
  put(file, MAGIC);
  put(file, int(m.frames.size()));
  for (auto& f : m.frames) file << f << '\0';
  put(file, m.pairs);
  put(file, m.weak);
  put(file, m.pruned);
  put(file, int(seeds.size()));
  for (auto& s : seeds) {
    for (double d : s.xyz.val) put(file, d);
    for (double d : s.color.val) put(file, saturate_cast<uchar>(d));
    put(file, s.radius);
    put(file, s.alpha);
  }
  file.close();
  check(bool(file));
  check(rename("live.tmp", "live.bin") == 0);
}
vector<Seed> cache(const string& path, const vector<View>& views, Map3D& m) {
  ifstream file(path, ios::binary);
  if (!file) return {};
  check(readVal<uint32_t>(file) == MAGIC);
  int n = readVal<int>(file);
  check(n >= 1 && n <= 256);
  set<string> valid;
  for (auto& v : views) valid.insert(v.name);
  for (int i = 0; i < n; i++) {
    string name;
    getline(file, name, '\0');
    if (!valid.count(name))
      return {};  // filtered/subsampled: recompute only on kept frames
  }
  m.pairs = readVal<int>(file);
  m.weak = readVal<int>(file);
  m.pruned = readVal<int>(file);
  int count = readVal<int>(file);
  check(count >= 32 && count <= 12000);
  vector<Seed> seeds(count);
  for (auto& s : seeds) {
    for (double& d : s.xyz.val) d = readVal<double>(file);
    check(norm(s.xyz) < 100);
    for (double& d : s.color.val) d = readVal<uchar>(file);
    s.radius = readVal<double>(file);
    s.alpha = readVal<double>(file);
    check(s.radius > 0 && s.radius < 2 && s.alpha > 0 && s.alpha < 1);
  }
  return seeds;
}
// CPU preview with SH degree 0. Keep the extension .bin so Brush will
// continue to initialize from COLMAP and never mistake this for a checkpoint.
int previewModel(const vector<Seed>& seeds, const vector<V>& sparse,
                 const vector<Vec3b>& rgb, double scale) {
  vector<Seed> rows = seeds;
  for (size_t i = 0; i < sparse.size() && rows.size() < 80000; i++) {
    Seed s;
    s.xyz = sparse[i] / scale;
    if (!(norm(s.xyz) < 20)) continue;
    s.color = rgb[i];
    s.radius = .008;
    s.alpha = .58;
    rows.push_back(s);
  }
  if (rows.size() < 120) return 0;
  ofstream ply("preview.bin", ios::binary);
  ply << "ply\nformat binary_little_endian 1.0\ncomment untrained fusion "
         "preview\nelement vertex "
      << rows.size() << "\n";
  for (auto name :
       {"x", "y", "z", "f_dc_0", "f_dc_1", "f_dc_2", "opacity", "scale_0",
        "scale_1", "scale_2", "rot_0", "rot_1", "rot_2", "rot_3"})
    ply << "property float " << name << "\n";
  ply << "end_header\n";
  for (const Seed& s : rows) {
    for (double d : s.xyz.val) put<float>(ply, d * scale);
    for (int k = 2; k >= 0; k--)
      put<float>(ply, (s.color[k] / 255. - .5) / .282094791773878);
    put<float>(ply, log(s.alpha / (1. - s.alpha)));
    for (int k = 0; k < 3; k++)
      put<float>(ply, log(clamp(s.radius, .002, .022) * scale));
    for (float q : {1.f, 0.f, 0.f, 0.f}) put<float>(ply, q);
  }
  ply.close();
  return ply ? int(rows.size()) : 0;
}
void merge(const string& path) {
  auto views = cameras();
  const string src = "sparse/0/points3D.bin", tmp = src + ".live";
  ifstream in(src, ios::binary);
  uint64_t count = readVal<uint64_t>(in), maxId = 0;
  check(count >= 32 && count < 2000000);
  vector<double> depth;
  vector<V> sparse;
  vector<Vec3b> colors;
  for (size_t i = 0; i < count; i++) {
    maxId = max(maxId, readVal<uint64_t>(in));
    V p;
    for (auto& x : p.val) x = readVal<double>(in);
    sparse.push_back(p);
    double z = (views[0].R * p + views[0].t)[2];
    if (z > 0 && isfinite(z)) depth.push_back(z);
    Vec3b rgb;
    for (int k = 2; k >= 0; k--) rgb[k] = readVal<uchar>(in);
    colors.push_back(rgb);
    in.seekg(8, ios::cur);
    auto n = readVal<uint64_t>(in);
    check(n < 100000);
    in.seekg(n * 8, ios::cur);
  }
  check(in.peek() == EOF && depth.size() >= 16 && maxId < UINT64_MAX - 12001);
  sort(depth.begin(), depth.end());
  Map3D m;
  if (path.empty()) m.scale = depth[depth.size() / 2] / 1.5;
  check(m.scale > 1e-7 && m.scale < 1e6);
  vector<Seed> seeds = path.empty() ? vector<Seed>{} : cache(path, views, m);
  bool reused = !seeds.empty();
  if (!reused) {
    // Bound post-capture work. Use contiguous pairs spread across the clip.
    size_t n = std::min<size_t>(views.size(), 36);
    for (size_t i = 0; i < n; i++) {
      size_t idx = views.size() == n
                       ? i
                       : (i / 3) * (views.size() - 3) / (n / 3 - 1) + i % 3;
      View v = views[idx];
      v.load("images/");
      m.push(std::move(v));
    }
    seeds = m.select();
  }
  // Limit drift/floating geometry to the neighborhood of the original
  // sparse model. Quantized coarse grid for constant time lookup.
  set<long long> near, occupied;
  for (auto p : sparse) {
    p /= m.scale;
    if (!(norm(p) < 100)) continue;
    occupied.insert(Map3D::cell(p));
    near.insert(Map3D::cell(p / 12.));
  }
  vector<Seed> accepted;
  for (auto& s : seeds) {
    bool supported = false;
    for (int i = -1; i <= 1 && !supported; i++)
      for (int j = -1; j <= 1 && !supported; j++)
        for (int k = -1; k <= 1 && !supported; k++)
          supported = near.count(Map3D::cell(s.xyz / 12. + V(i, j, k) * .015));
    if (!supported || !occupied.insert(Map3D::cell(s.xyz)).second) continue;
    accepted.push_back(s);
  }
  if (accepted.size() < 32) accepted.clear();
  int previewCount = previewModel(accepted, sparse, colors, m.scale);
  cout << "{\"preview\":" << previewCount
       << ",\"cache\":" << (reused ? "true" : "false")
       << ",\"pairs\":" << m.pairs << ",\"weak\":" << m.weak
       << ",\"pruned\":" << m.pruned << ",\"validated\":" << seeds.size()
       << ",\"added\":" << (accepted.size() < 32 ? 0 : accepted.size()) << "}"
       << endl;
  if (accepted.size() < 32) return;
  in.clear();
  in.seekg(8);
  ofstream out(tmp, ios::binary);
  put<uint64_t>(out, count + accepted.size());
  out << in.rdbuf();
  for (auto& s : accepted) {
    put(out, ++maxId);
    for (double value : s.xyz.val) put(out, value * m.scale);
    for (int i = 2; i >= 0; i--) put(out, saturate_cast<uchar>(s.color[i]));
    put(out, 0.);
    put(out, uint64_t(0));
  }
  out.close();
  check(bool(out) && rename(tmp.c_str(), src.c_str()) == 0);
}

void test() {
  RNG rng(17);
  Mat pattern(400, 480, CV_8U);
  rng.fill(pattern, RNG::UNIFORM, 0, 255);
  GaussianBlur(pattern, pattern, Size(3, 3), .7);
  for (int axis : {0, 1})
    for (int sign : {-1, 1}) {
      Map3D m, still, rot;
      for (int i = 0; i < 9; i++) {
        View v;
        v.size = Size(320, 240);
        v.K = R3(240, 0, 159.5, 0, 240, 119.5, 0, 0, 1);
        int shift = sign * i * 8;
        v.t = V();
        v.t[axis] = -shift / 120.;
        v.setPose(0, 0, 0, 1);
        v.gray = pattern(Rect(80 + (axis ? 0 : shift), 80 + (axis ? shift : 0),
                              320, 240))
                     .clone();
        if (i == 4) rectangle(v.gray, Rect(80, 50, 55, 110), Scalar(0), FILLED);
        cvtColor(v.gray, v.bgr, COLOR_GRAY2BGR);
        m.push(v);
        v.t = V();
        v.setPose(0, 0, 0, 1);
        still.push(v);
        v.setPose(0, sin(i * .01), 0, cos(i * .01));
        rot.push(v);
      }
      auto data = m.select();
      int bad = 0;
      for (auto& s : data)
        if (abs(s.xyz[2] - 2) > .075) bad++;
      cout << "axis=" << axis << " sign=" << sign << " pairs=" << m.pairs
           << " validated=" << data.size() << " outside_7.5cm=" << bad << endl;
      check(m.pairs > 0 && data.size() > 100 && bad * 20 < data.size());
      check(!still.pairs && !rot.pairs && still.seeds.empty() &&
            rot.seeds.empty());
    }
  Map3D weak;
  weak.fuse(V(0, 0, 1), V(20, 20, 20), .1, .25, 1);
  weak.seeds.front().checks = 3;
  check(weak.select().empty());
  cout << "PASS" << endl;
}
}  // namespace
int main(int argc, char** argv) {
  setpriority(PRIO_PROCESS, 0, 10);
  cv::setNumThreads(1);
  try {
    check(argc >= 2);
    string mode = argv[1];
    if (mode == "--self-test")
      test();
    else if (mode == "--stream")
      stream();
    else if (mode == "--merge")
      merge(argc == 3 ? argv[2] : "");
    else
      return 2;
  } catch (const exception& e) {
    cerr << e.what() << endl;
    return 1;
  }
  return 0;
}
