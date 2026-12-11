// Existing project where everything is deployed: it is never created nor destroyed here
variable "PROJECT" {
  type = string
}

// Zone of the hosts: its region is used for the networks
variable "ZONE" {
  type = string
}

variable "KEY_FILE" {
  type    = string
  default = "/home/jenkins/.ssh/testing-suma.pem"
}

// Public half of KEY_FILE, installed on the instances
variable "PUBLIC_KEY_FILE" {
  type = string
}

variable "ALLOWED_IPS" {
  type    = list(string)
  default = []
}

// Prefix of the shared infrastructure (networks, subnetworks, bastion): server pipelines look it up by this prefix
variable "NAME_PREFIX" {
  type    = string
  default = "mlm-bv-gce-"
}

// Set to false to deploy only the shared infrastructure (networks, subnetworks, bastion), without the mirror
variable "MIRROR_ENABLED" {
  type    = bool
  default = true
}

// Credentials are taken from GOOGLE_APPLICATION_CREDENTIALS
provider "google" {
  project = var.PROJECT
  zone    = var.ZONE
}

module "base" {
  source = "./modules/base"
  // Set product_version to empty to get the public tools repositories
  product_version = ""
  name_prefix     = var.NAME_PREFIX
  use_avahi       = false
  // Hosts are accessed with KEY_FILE only: the sumaform default ~/.ssh/id_ed25519.pub does not exist on Jenkins agents
  ssh_key_path = null
  provider_settings = {
    allowed_ips         = var.ALLOWED_IPS
    key_file            = var.KEY_FILE
    public_key_location = var.PUBLIC_KEY_FILE
  }
}

// The mirror lives in the private subnetwork: it is reachable from other hosts in the network and through the bastion only.
// dist.suse.de is not reachable from GCE: the pipeline rsyncs its content from a local mirror on suma-05
module "mirror" {
  count              = var.MIRROR_ENABLED ? 1 : 0
  source             = "./modules/mirror"
  base_configuration = module.base.configuration
  disable_cron       = true
  nfs_server         = false
  // Any key will do: without one, the default state has no own state and the mirror "require: sls: default" fail
  ssh_key_path = "./salt/controller/id_ed25519.pub"
  image        = "opensuse160o"
  // receives the content of the local mirror
  additional_packages = ["rsync"]
}

output "bastion_public_name" {
  value = lookup(module.base.configuration, "bastion_host", null)
}

output "gce_mirrors_private_name" {
  value = var.MIRROR_ENABLED ? module.mirror[0].configuration.hostnames : []
}
